// Node harness for app/src/main/assets/bluetooth-fetch.js.
// Run: node tools/bluetooth-fetch-test.js
// Exits non-zero on the first failed expectation.
const fs = require("fs");
const path = require("path");
const assert = require("assert");

global.window = global;
window.location = {
  href: "http://172.31.254.1:8082/",
  origin: "http://172.31.254.1:8082",
};
const calls = [];
window.fetch = async () => new Response("lan", { status: 200 });
window.StarPilotBLE = {
  request(id, json) {
    const payload = JSON.parse(json);
    calls.push(payload);
    setTimeout(() => window.__galaxyBleReply(id, {
      status: payload.path === "/api/status0" ? 0 : 200,
      headers: { "Content-Type": "application/json" },
      body: Buffer.from(JSON.stringify({ ok: payload.path }))
        .toString("base64"),
    }), payload.path === "/api/slow-dispatch" ? 50 : 0);
  },
  cancel(id) { calls.push({ cancel: id }); },
};
eval(fs.readFileSync(path.join(
  __dirname, "..", "app/src/main/assets/bluetooth-fetch.js"), "utf8"));

(async () => {
  let r = await window.fetch("/api/device/state");
  assert.strictEqual(r.status, 200);
  assert.strictEqual((await r.json()).ok, "/api/device/state");

  // URL-object input must tunnel too, not fall back to LAN.
  r = await window.fetch(new URL("/api/device/state", window.location.href));
  assert.strictEqual((await r.json()).ok, "/api/device/state");

  r = await window.fetch("/api/recordings/local");
  assert.strictEqual(r.status, 501);
  assert.strictEqual((await r.json()).error, "bluetooth_unavailable");

  r = await window.fetch("/data/runtime.json");
  assert.strictEqual((await r.json()).ok, "/api/companion/runtime");

  r = await window.fetch("https://example.com/api/x");
  assert.strictEqual(await r.text(), "lan");

  r = await window.fetch("/api/navigation/action", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ a: 1 }),
  });
  assert.strictEqual((await r.json()).ok, "/api/navigation/action");
  const post = calls[calls.length - 1];
  assert.strictEqual(
    Buffer.from(post.body, "base64").toString(), JSON.stringify({ a: 1 }));

  // status 0 from native is a failure, never a fake 200.
  await assert.rejects(window.fetch("/api/status0"), /Invalid Bluetooth/);

  const controller = new AbortController();
  const aborted = window.fetch("/api/slow", { signal: controller.signal });
  controller.abort();
  await assert.rejects(aborted, (e) => e.name === "AbortError");

  r = await window.fetch("/api/auth/login/");
  assert.strictEqual(r.status, 501);

  r = await window.fetch("/api/settings/restore", {
    method: "POST", body: "x".repeat(1024 * 1024 + 1),
  });
  assert.strictEqual(r.status, 501);

  // Abort after dispatch must cancel the native request.
  const late = new AbortController();
  const latePromise = window.fetch("/api/slow-dispatch",
    { signal: late.signal });
  await new Promise((resolve) => setTimeout(resolve, 10));
  late.abort();
  await assert.rejects(latePromise, (e) => e.name === "AbortError");
  assert.ok(calls.some((c) => c.cancel),
    "native cancel called on abort after dispatch");

  // Disabled bridge: API fetches fall through to LAN untouched.
  window.__galaxyBleDisable("stopped");
  r = await window.fetch("/api/device/state");
  assert.strictEqual(await r.text(), "lan");
  window.__galaxyBleEnable();
  r = await window.fetch("/api/device/state");
  assert.strictEqual((await r.json()).ok, "/api/device/state");

  console.log("bluetooth-fetch-test: OK");
})().catch((e) => { console.error(e); process.exit(1); });
