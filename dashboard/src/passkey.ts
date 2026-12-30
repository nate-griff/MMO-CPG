// The browser's half of passkeys (WebAuthn), and the calls that need no session.

export const passkeysSupported = () => typeof window.PublicKeyCredential === "function";

const encode = (data: ArrayBuffer) =>
  btoa(String.fromCharCode(...new Uint8Array(data))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");

const decode = (value: string) =>
  Uint8Array.from(atob(value.replace(/-/g, "+").replace(/_/g, "/")), (c) => c.charCodeAt(0));

export interface CreateOptions {
  challenge: string;
  rpId: string;
  userId: string;
  username: string;
  exclude?: string[];
}

export interface NewPasskey {
  id: string;
  clientDataJSON: string;
  authenticatorData: string;
  publicKey: string;
  publicKeyAlgorithm: number;
}

/** What the browser's passkey errors mean to the person looking at them. */
function explain(err: unknown): Error {
  if (err instanceof Error && err.name === "NotAllowedError") return new Error("The passkey request was cancelled or timed out.");
  if (err instanceof Error && err.name === "InvalidStateError") return new Error("This device already has a passkey for this account.");
  return err instanceof Error ? err : new Error("The passkey request failed.");
}

export async function makePasskey(options: CreateOptions): Promise<NewPasskey> {
  let credential: PublicKeyCredential;
  try {
    credential = (await navigator.credentials.create({
      publicKey: {
        challenge: decode(options.challenge),
        rp: { id: options.rpId, name: "MMO CPG" },
        user: { id: decode(options.userId), name: options.username, displayName: options.username },
        // ES256, then RS256.
        pubKeyCredParams: [
          { type: "public-key", alg: -7 },
          { type: "public-key", alg: -257 },
        ],
        // Kept on the device, so that signing in needs no name, and unlocked by the person.
        authenticatorSelection: { residentKey: "required", requireResidentKey: true, userVerification: "required" },
        excludeCredentials: (options.exclude ?? []).map((id) => ({ type: "public-key" as const, id: decode(id) })),
      },
    })) as PublicKeyCredential;
  } catch (err) {
    throw explain(err);
  }
  const response = credential.response as AuthenticatorAttestationResponse;
  const publicKey = response.getPublicKey();
  if (!publicKey) throw new Error("This kind of passkey is not supported.");
  return {
    id: credential.id,
    clientDataJSON: encode(response.clientDataJSON),
    authenticatorData: encode(response.getAuthenticatorData()),
    publicKey: encode(publicKey),
    publicKeyAlgorithm: response.getPublicKeyAlgorithm(),
  };
}

async function post(path: string, body?: unknown): Promise<Response> {
  return fetch(path, {
    method: "POST",
    credentials: "include",
    ...(body === undefined ? {} : { headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) }),
  });
}

async function refusal(res: Response): Promise<Error> {
  return new Error((await res.text()).trim() || `Request failed: ${res.status}`);
}

/** Makes an account that waits for an administrator. The codes are never shown again. */
export async function createAccount(username: string): Promise<{ accountId: string; recoveryCodes: string[] }> {
  const started = await post("/auth/passkey/register/start", { username });
  if (!started.ok) throw await refusal(started);
  const finished = await post("/auth/passkey/register/finish", await makePasskey(await started.json()));
  if (!finished.ok) throw await refusal(finished);
  return finished.json();
}

export type SignInResult = { signedIn: true; recoveryCodesLeft?: number } | { signedIn: false; accountId: string };

async function signInResult(res: Response): Promise<SignInResult> {
  if (res.ok) return { signedIn: true, ...(await res.json()) };
  if (res.status === 403 && res.headers.get("Content-Type")?.startsWith("application/json")) {
    return { signedIn: false, accountId: (await res.json()).accountId };
  }
  throw await refusal(res);
}

export async function signInWithPasskey(): Promise<SignInResult> {
  const started = await post("/auth/passkey/login/start");
  if (!started.ok) throw await refusal(started);
  const { challenge, rpId } = await started.json();
  let credential: PublicKeyCredential;
  try {
    credential = (await navigator.credentials.get({
      publicKey: { challenge: decode(challenge), rpId, userVerification: "required" },
    })) as PublicKeyCredential;
  } catch (err) {
    throw explain(err);
  }
  const response = credential.response as AuthenticatorAssertionResponse;
  return signInResult(
    await post("/auth/passkey/login/finish", {
      id: credential.id,
      clientDataJSON: encode(response.clientDataJSON),
      authenticatorData: encode(response.authenticatorData),
      signature: encode(response.signature),
    }),
  );
}

export async function signInWithRecoveryCode(code: string): Promise<SignInResult> {
  return signInResult(await post("/auth/recovery", { code }));
}

/** Read by the Account tab after a sign-in with a recovery code. */
export const RECOVERED_KEY = "mmo-cpg:recovered";

/** Starts the page again as whoever just signed in. */
export function enter(result: SignInResult) {
  if (result.signedIn && result.recoveryCodesLeft !== undefined) {
    try {
      sessionStorage.setItem(RECOVERED_KEY, String(result.recoveryCodesLeft));
      // Where a new passkey is added.
      localStorage.setItem("mmo-cpg:view", "account");
    } catch {
      // No storage: they land on the usual view.
    }
  }
  window.location.reload();
}
