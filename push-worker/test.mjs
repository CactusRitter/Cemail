// Offline tests for worker.js: `node push-worker/test.mjs` (Node 18+). KV and FCM are faked; nothing leaves the machine.
import assert from "node:assert/strict";
import { createSign, generateKeyPairSync } from "node:crypto";
import worker from "./worker.js";

const { privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
const SA = JSON.stringify({
  project_id: "p", client_email: "sa@p.iam", private_key: privateKey.export({ type: "pkcs8", format: "pem" }),
});

const store = new Map();
const KV = {
  get: async (k) => store.get(k) ?? null,
  put: async (k, v) => void store.set(k, v),
  delete: async (k) => void store.delete(k),
};
const env = { KV, APP_KEY: "mail-key", CAL_APP_KEY: "cal-key", PUBSUB_SECRET: "ps", FCM_SA: SA, CLIENT_IDS: "mail-app, cal-app" };

// ID tokens as Google and Microsoft sign them, with keys of our own
const google = generateKeyPairSync("rsa", { modulusLength: 2048 });
const stranger = generateKeyPairSync("rsa", { modulusLength: 2048 });
const PERSONAL = "9188040d-6c67-4c5b-b112-36a304b66dad";
const COMPANY = "11111111-2222-3333-4444-555555555555";
const jwk = (pair, extra) => ({ ...pair.publicKey.export({ format: "jwk" }), ...extra });
const b64 = (x) => Buffer.from(typeof x === "string" ? x : JSON.stringify(x)).toString("base64url");
const sign = (claims, { key = google.privateKey, kid = "g1", alg = "RS256" } = {}) => {
  const text = `${b64({ alg, kid })}.${b64(claims)}`;
  return `${text}.${createSign("RSA-SHA256").update(text).sign(key).toString("base64url")}`;
};
const later = () => Math.floor(Date.now() / 1000) + 3000;
const gClaims = (email, extra) => ({ iss: "https://accounts.google.com", aud: "mail-app", email, email_verified: true, exp: later(), ...extra });
const mClaims = (tid, names, extra) => ({ iss: `https://login.microsoftonline.com/${tid}/v2.0`, tid, aud: "cal-app", exp: later(), ...names, ...extra });
const g = (email, extra, how) => sign(gClaims(email, extra), how);
const m = (tid, names, extra) => sign(mClaims(tid, names, extra), { kid: "m1" });
let keyReads = 0;

let sent = [];
globalThis.fetch = async (url, init) => {
  if (String(url).includes("oauth2/v3/certs")) return keyReads++, Response.json({ keys: [jwk(google, { kid: "g1" })] });
  if (String(url).includes("discovery/v2.0/keys")) return Response.json({ keys: [jwk(google, { kid: "m1", issuer: "https://login.microsoftonline.com/{tenantid}/v2.0" })] });
  if (String(url).includes("oauth2.googleapis.com")) return Response.json({ access_token: "at", expires_in: 3000 });
  sent.push(JSON.parse(init.body).message);
  return new Response("{}");
};

const pending = [];
const ctx = { waitUntil: (p) => pending.push(p) };
const call = async (path, { method = "POST", headers = {}, body } = {}) => {
  const res = await worker.fetch(new Request("https://w" + path, {
    method, headers: { "Content-Type": "application/json", ...headers }, body: body === undefined ? undefined : JSON.stringify(body),
  }), env, ctx);
  await Promise.all(pending.splice(0));
  return res;
};
const calHdr = { "X-Celander-Key": "cal-key" };
const TOKEN = "t".repeat(30);
const reg = (extra = {}) => call("/cal/register", {
  headers: calHdr,
  body: {
    token: TOKEN,
    proofs: [g("a@x.com"), m(PERSONAL, { email: "B@y.com" })],
    accounts: [
      { email: "A@x.com", provider: "google", channels: [{ id: "chan-12345", token: "secret-123" }] },
      { email: "b@y.com", provider: "microsoft", subscription: { id: "sub-12345", clientState: "state-1234" } },
    ],
    ...extra,
  },
});
const gcal = (h) => call("/gcal", { headers: h });

// registration
assert.equal((await call("/cal/register", { body: { token: TOKEN, accounts: [] } })).status, 403);
assert.equal((await call("/cal/register", { headers: { "X-Cemail-Key": "mail-key" }, body: { token: TOKEN, accounts: [] } })).status, 403);
assert.equal((await call("/cal/register", { headers: calHdr, body: { token: "short", accounts: [] } })).status, 400);
assert.equal((await reg()).status, 200);
assert.deepEqual(JSON.parse(store.get("cal:em2:a@x.com")), [TOKEN]);
assert.ok(store.has("cal:g:chan-12345") && store.has("cal:ms:sub-12345"));
assert.ok(![...store.keys()].some((k) => k.startsWith("em2:") || k.startsWith("ms:")), "mail keys untouched");

// Google webhook
const good = { "X-Goog-Channel-ID": "chan-12345", "X-Goog-Channel-Token": "secret-123", "X-Goog-Resource-State": "exists" };
assert.equal((await gcal({ ...good, "X-Goog-Resource-State": "sync" })).status, 200);
assert.equal((await gcal({ ...good, "X-Goog-Channel-Token": "wrong" })).status, 200);
assert.equal((await gcal({ ...good, "X-Goog-Channel-ID": "unknown-id" })).status, 200);
assert.equal(sent.length, 0, "no push for sync / bad token / unknown channel");
assert.equal((await gcal(good)).status, 200);
assert.equal(sent.length, 1);
assert.deepEqual(sent[0].data, { type: "gcal", email: "a@x.com", channelId: "chan-12345" });
assert.equal(sent[0].android.priority, "HIGH");

// Graph: calendar subscription -> mscal, mail subscription -> microsoft
store.set("ms:mailsub-1", JSON.stringify({ email: "m@z.com", state: "mailstate1" }));
store.set("em2:m@z.com", JSON.stringify(["m".repeat(30)]));
sent = [];
const graph = (v) => call("/graph", { body: { value: v } });
assert.equal(await (await call("/graph?validationToken=abc")).text(), "abc");
assert.equal((await graph([{ subscriptionId: "sub-12345", clientState: "bad" }])).status, 202);
assert.equal(sent.length, 0);
await graph([{ subscriptionId: "sub-12345", clientState: "state-1234" }, { subscriptionId: "sub-12345", clientState: "state-1234" }]);
assert.equal(sent.length, 1);
assert.deepEqual(sent[0].data, { type: "mscal", email: "b@y.com" });
sent = [];
await graph([{ subscriptionId: "mailsub-1", clientState: "mailstate1" }]);
assert.deepEqual(sent.map((m) => m.data), [{ type: "microsoft", email: "m@z.com" }]);

// a token follows exactly the accounts of its last call; unregister removes it
await call("/cal/register", { headers: calHdr, body: { token: TOKEN, proofs: [g("c@x.com")], accounts: [{ email: "c@x.com", provider: "google" }], previous: ["a@x.com", "b@y.com"] } });
assert.equal(store.has("cal:em2:a@x.com"), false);
assert.deepEqual(JSON.parse(store.get("cal:em2:c@x.com")), [TOKEN]);
assert.equal((await call("/cal/unregister", { headers: calHdr, body: { token: TOKEN, emails: ["c@x.com"] } })).status, 200);
assert.equal(store.has("cal:em2:c@x.com"), false);

// Cemail's own routes keep working and stay isolated from cal:
assert.equal((await call("/register", { headers: { "X-Cemail-Key": "mail-key" }, body: { token: TOKEN, emails: ["q@x.com"], proofs: [g("q@x.com")] } })).status, 200);
assert.deepEqual(JSON.parse(store.get("em2:q@x.com")), [TOKEN]);
assert.equal((await call("/register", { headers: calHdr, body: { token: TOKEN, emails: ["q@x.com"] } })).status, 403);
assert.equal((await call("/", { method: "GET" })).status, 200);

// Nobody follows an address that is not theirs: the app key alone (it is in the APK) is not enough
const mail = { "X-Cemail-Key": "mail-key" };
const THIEF = "x".repeat(30);
const follow = async (proofs, email = "victim@x.com") => (await call("/register", { headers: mail, body: { token: THIEF, emails: [email], proofs } })).status;
store.set("em2:victim@x.com", JSON.stringify([TOKEN]));
const bad = {
  "no proof": undefined,
  "another account": [g("thief@x.com")],
  "another app": [g("victim@x.com", { aud: "some-other-app" })],
  "expired": [g("victim@x.com", { exp: later() - 9000 })],
  "address not verified": [g("victim@x.com", { email_verified: false })],
  "signed by someone else": [g("victim@x.com", {}, { key: stranger.privateKey })],
  "unknown key": [g("victim@x.com", {}, { kid: "zzz" })],
  "not signed": [`${b64({ alg: "none", kid: "g1" })}.${b64(gClaims("victim@x.com"))}.`],
  "changed after signing": [(() => { const [h, , sig] = g("thief@x.com").split("."); return `${h}.${b64(gClaims("victim@x.com"))}.${sig}`; })()],
  "another issuer": [g("victim@x.com", { iss: "https://evil.example" })],
  "a company that writes any address": [m(COMPANY, { email: "victim@x.com", preferred_username: "thief@evil.example" })],
  "rubbish": ["a.b.c", "", 7, null],
};
for (const [what, proofs] of Object.entries(bad)) {
  assert.equal(await follow(proofs), 403, what);
  assert.deepEqual(JSON.parse(store.get("em2:victim@x.com")), [TOKEN], what);
}
assert.equal(await follow([g("victim@x.com")]), 200);
assert.deepEqual(JSON.parse(store.get("em2:victim@x.com")), [TOKEN, THIEF]);
assert.equal(await follow([m(COMPANY, { preferred_username: "Someone@firm.com" })], "someone@firm.com"), 200);
assert.ok(keyReads <= 2, "unknown keys do not make us ask Google each time");
// a version that sends no proof keeps the phone it had, and can still take it away
assert.equal((await call("/register", { headers: mail, body: { token: TOKEN, emails: ["victim@x.com"] } })).status, 403);
assert.deepEqual(JSON.parse(store.get("em2:victim@x.com")), [TOKEN, THIEF]);
assert.equal((await call("/unregister", { headers: mail, body: { token: THIEF, emails: ["victim@x.com"] } })).status, 200);
assert.deepEqual(JSON.parse(store.get("em2:victim@x.com")), [TOKEN]);
// subscriptions and channels too: with one of their own a stranger could wake the phone all day
const sub = { subscriptionId: "sub-fake-1", email: "victim@x.com", clientState: "whatever1" };
assert.equal((await call("/register-ms", { headers: mail, body: sub })).status, 403);
assert.equal((await call("/register-ms", { headers: mail, body: { ...sub, proofs: [g("thief@x.com")] } })).status, 403);
assert.equal(store.has("ms:sub-fake-1"), false);
assert.equal((await call("/register-ms", { headers: mail, body: { ...sub, proofs: [g("victim@x.com")] } })).status, 200);
const cal = { token: THIEF, accounts: [{ email: "victim@x.com", provider: "google", channels: [{ id: "chan-fake1", token: "secret-999" }] }] };
assert.equal((await call("/cal/register", { headers: calHdr, body: cal })).status, 403);
assert.equal(store.has("cal:g:chan-fake1") || store.has("cal:em2:victim@x.com"), false);
// too much of anything
assert.equal((await call("/graph", { headers: { "Content-Length": "999999" }, body: {} })).status, 413);

console.log("push-worker tests ok");
