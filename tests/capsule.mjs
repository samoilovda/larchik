// Opens the page CapsuleTest has made with the page's own code, by WebCrypto and by hand. Usage: node tests/capsule.mjs
import { readFileSync, readdirSync } from "node:fs";
import { createHash, createHmac, createCipheriv, randomBytes } from "node:crypto";
import assert from "node:assert/strict";
const root = new URL("../build/capsule/", import.meta.url), page = readFileSync(new URL("page.html", root), "utf8");
const data = Buffer.from(page.match(/<script id="data"[^>]*>([^<]*)</)[1], "base64");
const code = page.match(/<script>\n([\s\S]*?)<\/script>/)[1];
const { unlock, sha, hand, aes } = new Function(code + "\nreturn {unlock,sha,hand,aes}")();
for (const size of [0, 1, 55, 56, 63, 64, 65, 119, 1000]) {
  const d = new Uint8Array(randomBytes(size)), key = new Uint8Array(randomBytes(size % 90 + 1)), k = new Uint8Array(randomBytes(32)), c = new Uint8Array(16).fill(255, 5); c[15] = 250;
  assert.equal(Buffer.from(sha(d)).toString("hex"), createHash("sha256").update(d).digest("hex"));
  assert.equal(Buffer.from(hand(key)(d)).toString("hex"), createHmac("sha256", key).update(d).digest("hex"));
  assert.equal(Buffer.from(aes(k, c, d)).toString("hex"), createCipheriv("aes-256-ctr", k, c).update(d).toString("hex"));
}
const names = readdirSync(new URL("files/", root)).map(n => n.normalize("NFC")).sort();
for (const plain of [false, true]) {
  // Й typed as two characters is the same password.
  for (const word of ["пароль й", "пароль и\u0306"]) {
    const files = await unlock(word, new Uint8Array(data), plain);
    assert.deepEqual(files.map(f => f[0].normalize("NFC")).sort(), names);
    for (const [name, bytes] of files) assert.ok(readFileSync(new URL("files/" + encodeURIComponent(name), root)).equals(Buffer.from(bytes)), name);
  }
  assert.equal(await unlock("другой", new Uint8Array(data), plain), null);
  for (const at of [0, 20, 35, 40, 70, data.length - 1]) { const bad = new Uint8Array(data); bad[at] ^= 1; assert.equal(await unlock("пароль й", bad, plain), null); }
}
console.log("capsule.mjs: ok");
