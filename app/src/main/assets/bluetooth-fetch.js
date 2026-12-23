// ParamAuto's Galaxy-over-Bluetooth fetch bridge.
//
// GalaxyWebActivity injects this once per page (wrapper flag
// window.__ppaBleFetchInstalled, self-guard __ppaBleFetchBridge)
// when the BLE bridge is live. It
// routes same-origin Galaxy API calls through the native
// StarPilotBLE JavascriptInterface instead of the network:
//
//   StarPilotBLE.request(id, JSON.stringify({method, path, headers, body}))
//   StarPilotBLE.cancel(id)
//   window.__galaxyBleReply(id, {status, headers, body: "<base64>"})
//   window.__galaxyBleReply(id, {error: "..."})
//
// `body` is base64 in both directions so binary payloads survive.
// Non-API and cross-origin fetches keep the page's original fetch
// (the shell itself loaded over LAN/hotspot, so that path exists);
// only /api/* is tunneled. Heavy/media endpoints answer 501
// bluetooth_unavailable immediately instead of saturating BLE —
// the same set the official companion refuses over Bluetooth.
(function () {
  if (window.__ppaBleFetchBridge) return;
  window.__ppaBleFetchBridge = true;

  var originalFetch = window.fetch.bind(window);
  var pending = Object.create(null);
  var nextId = 1;
  // Per-page nonce: ids restart per load, and a native reply
  // from the previous page must never resolve this page's
  // request with the same numeric id.
  var idPrefix = Math.random().toString(36).slice(2, 8) + "-";
  var bridgeEnabled = true;
  var MAX_BODY_BYTES = 1024 * 1024;
  var REQUEST_TIMEOUT_MS = 120000;

  var BLOCKED_PREFIXES = [
    "/api/recordings/",
    "/api/replay/",
    "/api/cameras/",
    "/api/navigation/map/tiles/"
  ];
  var BLOCKED_PATHS = [
    "/api/starport/upload",
    "/api/spotify/upload",
    "/api/maps/start",
    "/api/companion/uplink",
    "/api/companion/app.apk",
    "/api/auth/login",
    "/api/auth/logout"
  ];

  function blockedResponse() {
    return new Response(
      JSON.stringify({ error: "bluetooth_unavailable" }),
      { status: 501, headers: { "Content-Type": "application/json" } });
  }

  function isBlocked(path) {
    var normalized = path.replace(/\/+$/, "") || "/";
    if (BLOCKED_PATHS.indexOf(normalized) !== -1) return true;
    for (var i = 0; i < BLOCKED_PREFIXES.length; i++) {
      if (path.indexOf(BLOCKED_PREFIXES[i]) === 0) return true;
    }
    return false;
  }

  function bytesToBase64(bytes) {
    var binary = "";
    var chunk = 0x8000;
    for (var i = 0; i < bytes.length; i += chunk) {
      binary += String.fromCharCode.apply(
        null, bytes.subarray(i, i + chunk));
    }
    return window.btoa(binary);
  }

  function base64ToBytes(base64) {
    var binary = window.atob(base64 || "");
    var bytes = new Uint8Array(binary.length);
    for (var i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return bytes;
  }

  function takePending(id, cancelNative) {
    var entry = pending[id];
    if (!entry) return null;
    delete pending[id];
    if (entry.cleanup) entry.cleanup();
    if (cancelNative) {
      try { window.StarPilotBLE.cancel(id); } catch (e) { /* gone */ }
    }
    return entry;
  }

  window.__galaxyBleReply = function (id, payload) {
    var entry = takePending(id, false);
    if (!entry) return;
    if (!payload || payload.error) {
      entry.reject(new TypeError(
        (payload && payload.error) || "Bluetooth request failed"));
      return;
    }
    var status = typeof payload.status === "number" ? payload.status : 200;
    if (!Number.isInteger(status) || status < 200 || status > 599) {
      entry.reject(new TypeError(
        "Invalid Bluetooth response status: " + status));
      return;
    }
    // Response rejects a body on null-body statuses.
    var nullBody = status === 204 || status === 205 || status === 304;
    try {
      entry.resolve(new Response(
        nullBody ? null : base64ToBytes(payload.body),
        { status: status, headers: payload.headers || {} }));
    } catch (e) {
      entry.reject(e);
    }
  };

  // GalaxyWebActivity calls this when BLE routing stops so no
  // fetch promise (or its closures) outlives the bridge.
  window.__galaxyBleEnable = function () { bridgeEnabled = true; };
  window.__galaxyBleDisable = function (reason) {
    // Stop tunneling (later fetches use LAN untouched) and
    // settle everything in flight.
    bridgeEnabled = false;
    window.__galaxyBleAbortAll(reason);
  };
  window.__galaxyBleAbortAll = function (reason) {
    Object.keys(pending).forEach(function (id) {
      var entry = takePending(id, true);
      if (entry) {
        entry.reject(new TypeError(reason || "Bluetooth bridge stopped"));
      }
    });
  };

  // Oversize body size without buffering it, or -1 when not
  // provably oversize (FormData, streams, undeclared Request
  // bodies — those are capped after reading): oversize known
  // bodies 501 immediately instead of copying megabytes only
  // to discard them.
  function provablyOversizeBytes(input, init) {
    if (!(init && init.body != null) && isRequest(input) &&
        input.headers) {
      var declared = Number(input.headers.get("content-length"));
      if (Number.isFinite(declared) && declared > MAX_BODY_BYTES) {
        return declared;
      }
    }
    var body = init && init.body;
    if (body == null) return -1;
    if (typeof Blob !== "undefined" && body instanceof Blob) return body.size;
    if (body instanceof ArrayBuffer) return body.byteLength;
    if (ArrayBuffer.isView(body)) return body.byteLength;
    if (typeof body === "string") {
      if (body.length > MAX_BODY_BYTES) return body.length;
      if (body.length * 3 <= MAX_BODY_BYTES) return body.length;
      return new TextEncoder().encode(body).length;
    }
    return -1;
  }

  // Resolves {buffer, contentType}: for FormData/Blob/
  // URLSearchParams bodies the Content-Type (multipart boundary
  // included) is generated by the fetch machinery, so capture
  // the one Response derives instead of dropping it.
  function bodyBytes(input, init, method) {
    if (init && init.body != null) {
      var derived = new Response(init.body);
      var contentType = derived.headers.get("content-type");
      return derived.arrayBuffer().then(function (buffer) {
        return { buffer: buffer, contentType: contentType };
      });
    }
    if (isRequest(input) && method !== "GET" && method !== "HEAD") {
      return input.clone().arrayBuffer().then(function (buffer) {
        return { buffer: buffer, contentType: null };
      });
    }
    return Promise.resolve(
      { buffer: new ArrayBuffer(0), contentType: null });
  }

  function isRequest(input) {
    return typeof Request !== "undefined" && input instanceof Request;
  }

  function extractHeaders(input, init) {
    var headers = {};
    var source = (init && init.headers) ||
      (isRequest(input) && input.headers);
    if (source) {
      new Headers(source).forEach(function (value, key) {
        headers[key] = value;
      });
    }
    return headers;
  }

  function abortReason(signal) {
    return signal && signal.reason !== undefined
      ? signal.reason : new DOMException("Aborted", "AbortError");
  }

  function dispatchBleRequest(method, fullPath, headers, bytes, signal) {
    return new Promise(function (resolve, reject) {
      var id = idPrefix + (nextId++);
      var entry = { resolve: resolve, reject: reject, cleanup: null };
      pending[id] = entry;
      var timer = setTimeout(function () {
        if (takePending(id, true)) {
          reject(new TypeError("Bluetooth request timed out"));
        }
      }, REQUEST_TIMEOUT_MS);
      var cleanups = [function () { clearTimeout(timer); }];
      entry.cleanup = function () {
        cleanups.forEach(function (fn) { fn(); });
      };
      if (signal && signal.aborted) {
        // Aborted while the body was being read: the abort
        // event already fired, a listener would never run.
        delete pending[id];
        entry.cleanup();
        reject(abortReason(signal));
        return;
      }
      if (signal) {
        var onAbort = function () {
          if (takePending(id, true)) reject(abortReason(signal));
        };
        signal.addEventListener("abort", onAbort, { once: true });
        cleanups.push(function () {
          signal.removeEventListener("abort", onAbort);
        });
      }
      try {
        window.StarPilotBLE.request(id, JSON.stringify({
          method: method,
          path: fullPath,
          headers: headers,
          body: bytes.length ? bytesToBase64(bytes) : ""
        }));
      } catch (e) {
        delete pending[id];
        entry.cleanup();
        reject(new TypeError("Bluetooth bridge unavailable"));
      }
    });
  }

  window.fetch = function (input, init) {
    // Fetch contract: never throw synchronously — every failure
    // is a rejected Promise the caller can .catch().
    try {
      var rawUrl = typeof input === "string" ? input
        : (isRequest(input) ? input.url : String(input));
      var url = new URL(rawUrl, window.location.href);
      if (url.origin !== window.location.origin) {
        return originalFetch(input, init);
      }
      var path = url.pathname;
      if (path === "/data/runtime.json") path = "/api/companion/runtime";
      if (path.indexOf("/api/") !== 0) return originalFetch(input, init);
      if (!bridgeEnabled) return originalFetch(input, init);
      if (isBlocked(path)) return Promise.resolve(blockedResponse());
      if (!window.StarPilotBLE ||
          typeof window.StarPilotBLE.request !== "function") {
        return Promise.reject(new TypeError("Bluetooth bridge unavailable"));
      }
      var signal = (init && init.signal) ||
        (isRequest(input) && input.signal);
      if (signal && signal.aborted) {
        return Promise.reject(abortReason(signal));
      }
      if (provablyOversizeBytes(input, init) > MAX_BODY_BYTES) {
        return Promise.resolve(blockedResponse());
      }
      var method = ((init && init.method) ||
        (isRequest(input) && input.method) || "GET").toUpperCase();
      if ((method === "GET" || method === "HEAD") &&
          init && init.body != null) {
        return Promise.reject(
          new TypeError("Request with GET/HEAD method cannot have body"));
      }
      var headers = extractHeaders(input, init);
      var rewritten = url.pathname === "/data/runtime.json";
      var fullPath = rewritten ? path : path + url.search;
      return bodyBytes(input, init, method).then(function (body) {
        if (!bridgeEnabled) {
          throw new TypeError("Bluetooth bridge stopped");
        }
        var bytes = new Uint8Array(body.buffer);
        if (body.contentType && !headers["content-type"]) {
          headers["content-type"] = body.contentType;
        }
        if (bytes.length > MAX_BODY_BYTES) return blockedResponse();
        return dispatchBleRequest(method, fullPath, headers, bytes, signal);
      });
    } catch (e) {
      return Promise.reject(e);
    }
  };
})();
