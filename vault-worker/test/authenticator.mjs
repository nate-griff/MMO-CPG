// A passkey in software: the answers a browser would send for one.
import { createHash, generateKeyPairSync, randomBytes, sign } from "node:crypto";

const sha256 = (value) => createHash("sha256").update(value).digest();
const b64 = (value) => Buffer.from(value).toString("base64url");
const clientData = (type, challenge, origin) => Buffer.from(JSON.stringify({ type, challenge, origin, crossOrigin: false }));

function authData(rpId, flags, count, credentialId) {
  const head = Buffer.alloc(5);
  head[0] = flags;
  head.writeUInt32BE(count, 1);
  const parts = [sha256(rpId), head];
  if (credentialId) {
    const length = Buffer.alloc(2);
    length.writeUInt16BE(credentialId.length);
    parts.push(Buffer.alloc(16), length, credentialId);
  }
  return Buffer.concat(parts);
}

/** `flags` defaults to "present and verified"; `count` stays 0, as a synced passkey's does. */
export function authenticator() {
  const { publicKey, privateKey } = generateKeyPairSync("ec", { namedCurve: "P-256" });
  const credentialId = randomBytes(16);
  return {
    id: b64(credentialId),
    create({ challenge, rpId }, origin, { flags = 0x45, count = 0 } = {}) {
      return {
        id: b64(credentialId),
        clientDataJSON: b64(clientData("webauthn.create", challenge, origin)),
        authenticatorData: b64(authData(rpId, flags, count, credentialId)),
        publicKey: b64(publicKey.export({ format: "der", type: "spki" })),
        publicKeyAlgorithm: -7,
      };
    },
    get({ challenge, rpId }, origin, { flags = 0x05, count = 0, type = "webauthn.get" } = {}) {
      const data = authData(rpId, flags, count);
      const client = clientData(type, challenge, origin);
      return {
        id: b64(credentialId),
        clientDataJSON: b64(client),
        authenticatorData: b64(data),
        signature: b64(sign("sha256", Buffer.concat([data, sha256(client)]), privateKey)),
      };
    },
  };
}
