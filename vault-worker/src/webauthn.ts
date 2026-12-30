// Checks what a browser says a passkey did (WebAuthn). No attestation is asked
// for, so a new passkey's public key is taken as the browser gives it. That is
// all the browser could be made to prove without one.
import { createHash, createPublicKey, verify } from "node:crypto";
import { HttpError } from "./http";

/** ES256 and RS256, which every passkey provider offers one of. */
export const algorithms = [-7, -257];

const userPresent = 0x01;
const userVerified = 0x04;
const hasCredential = 0x40;

const bad = () => new HttpError(400, "that passkey answer could not be checked");

export function decode(value: string): Buffer {
  if (value === "" || !/^[A-Za-z0-9_-]+$/.test(value)) throw bad();
  return Buffer.from(value, "base64url");
}

const sha256 = (value: string | Buffer) => createHash("sha256").update(value).digest();

/** The challenge the browser signed, after checking what kind of answer this is and which site asked. */
export function readClientData(encoded: string, type: "webauthn.create" | "webauthn.get", origin: string): string {
  let data: { type?: unknown; challenge?: unknown; origin?: unknown; crossOrigin?: unknown };
  try {
    data = JSON.parse(decode(encoded).toString("utf8")) ?? {};
  } catch {
    throw bad();
  }
  if (data.type !== type || typeof data.challenge !== "string") throw bad();
  if (data.origin !== origin || data.crossOrigin === true) throw new HttpError(400, "that passkey was used on another site");
  return data.challenge;
}

/**
 * The authenticator's own statement. The person must have been there and been
 * verified, by a fingerprint, face or PIN, since a passkey is all they show.
 */
export function readAuthenticatorData(encoded: string, rpId: string): { signCount: number; credentialId: string } {
  const data = decode(encoded);
  if (data.length < 37 || !data.subarray(0, 32).equals(sha256(rpId))) throw bad();
  const flags = data[32]!;
  if (!(flags & userPresent) || !(flags & userVerified)) throw new HttpError(400, "the passkey did not check who you are");
  let credentialId = "";
  if (flags & hasCredential) {
    // After a 16-byte model ID: the length of the credential ID, then the ID.
    if (data.length < 55) throw bad();
    const length = data.readUInt16BE(53);
    if (length === 0 || data.length < 55 + length) throw bad();
    credentialId = data.subarray(55, 55 + length).toString("base64url");
  }
  return { signCount: data.readUInt32BE(33), credentialId };
}

function publicKey(encoded: string, algorithm: number) {
  let key;
  try {
    key = createPublicKey({ key: decode(encoded), format: "der", type: "spki" });
  } catch {
    throw bad();
  }
  const details = key.asymmetricKeyDetails;
  const fits =
    (algorithm === -7 && key.asymmetricKeyType === "ec" && details?.namedCurve === "prime256v1") ||
    (algorithm === -257 && key.asymmetricKeyType === "rsa" && (details?.modulusLength ?? 0) >= 2048);
  if (!fits) throw bad();
  return key;
}

/** Refuses a key this vault could not check a signature with later. */
export function checkPublicKey(encoded: string, algorithm: number): void {
  publicKey(encoded, algorithm);
}

export function checkSignature(
  key: { public_key: string; algorithm: number },
  authenticatorData: string,
  clientData: string,
  signature: string,
): void {
  const signed = Buffer.concat([decode(authenticatorData), sha256(decode(clientData))]);
  let good = false;
  try {
    good = verify("sha256", signed, publicKey(key.public_key, key.algorithm), decode(signature));
  } catch {
    // A signature of the wrong shape.
  }
  if (!good) throw bad();
}
