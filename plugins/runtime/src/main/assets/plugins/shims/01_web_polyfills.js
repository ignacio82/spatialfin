// SpatialFin Clean-Room Web Polyfills & Integrity Controls (GPLv3)
(function () {
    "use strict";

    const __primJsonParse = JSON.parse;
    const __primJsonStringify = JSON.stringify;
    const __primDefineProperty = Object.defineProperty;
    const __primFreeze = Object.freeze;
    const __primGetPrototypeOf = Object.getPrototypeOf;
    const __primHasOwn = Object.prototype.hasOwnProperty;

    function deepFreeze(obj, seen) {
        if (obj === null || (typeof obj !== "object" && typeof obj !== "function")) {
            return obj;
        }
        const visited = seen || [];
        if (visited.indexOf(obj) >= 0) return obj;
        visited.push(obj);
        const keys = Object.getOwnPropertyNames(obj);
        for (let i = 0; i < keys.length; i++) {
            const k = keys[i];
            if (typeof obj === "function" && (k === "caller" || k === "callee" || k === "arguments")) {
                continue;
            }
            const desc = Object.getOwnPropertyDescriptor(obj, k);
            if (desc && "value" in desc) {
                deepFreeze(desc.value, visited);
            }
        }
        return __primFreeze(obj);
    }

    function defineConst(name, value) {
        __primDefineProperty(globalThis, name, {
            value: value,
            writable: false,
            configurable: false,
            enumerable: true,
        });
    }

    defineConst("__spatialfinParseJson", function (s) {
        return __primJsonParse(s);
    });
    defineConst("__spatialfinStringifyJson", function (v) {
        return __primJsonStringify(v);
    });
    defineConst("global", globalThis);
    defineConst("window", globalThis);
    defineConst("self", globalThis);
    defineConst("IS_TESTING", false);

    // Binary-safe Base64 via native JCA utilitiesBridge
    defineConst("atob", function (data) {
        return utilitiesBridge.atob(String(data ?? ""));
    });
    defineConst("btoa", function (data) {
        return utilitiesBridge.btoa(String(data ?? ""));
    });

    // Invocation-scoped timers (rejecting string code callbacks unconditionally)
    let __timerSeq = 0;
    const __cancelledTimers = {};
    defineConst("setTimeout", function (fn, delay) {
        if (typeof fn !== "function") {
            throw new Error("EVAL_DENIED: setTimeout requires a function callback");
        }
        const id = ++__timerSeq;
        if (id > 16000) {
            throw new Error("Timer quota exceeded");
        }
        const args = [];
        for (let i = 2; i < arguments.length; i++) args.push(arguments[i]);
        Promise.resolve().then(function () {
            if (!__cancelledTimers[id]) {
                fn.apply(undefined, args);
            }
            delete __cancelledTimers[id];
        });
        return id;
    });
    defineConst("clearTimeout", function (id) {
        __cancelledTimers[id] = true;
    });
    defineConst("setInterval", function (fn) {
        if (typeof fn !== "function") {
            throw new Error("EVAL_DENIED: setInterval requires a function callback");
        }
        throw new Error("Persistent setInterval is unsupported in v1");
    });
    defineConst("clearInterval", function () {});
    defineConst("requestAnimationFrame", function (fn) {
        return setTimeout(fn, 0);
    });

    // UTF-8 TextEncoder / TextDecoder
    class TextEncoder {
        constructor() {
            this.encoding = "utf-8";
        }
        encode(input) {
            const bytes = utilitiesBridge.stringToBytes(String(input ?? ""));
            return new Uint8Array(bytes);
        }
    }
    class TextDecoder {
        constructor(label) {
            this.encoding = String(label || "utf-8").toLowerCase();
        }
        decode(input) {
            if (!input) return "";
            let view;
            if (input instanceof Uint8Array) {
                view = input;
            } else if (input instanceof ArrayBuffer) {
                view = new Uint8Array(input);
            } else if (input.buffer instanceof ArrayBuffer) {
                view = new Uint8Array(input.buffer, input.byteOffset || 0, input.byteLength || 0);
            } else {
                view = new Uint8Array(input);
            }
            const arr = new Array(view.length);
            for (let i = 0; i < view.length; i++) arr[i] = view[i];
            return utilitiesBridge.bytesToString(arr);
        }
    }
    defineConst("TextEncoder", TextEncoder);
    defineConst("TextDecoder", TextDecoder);

    // URLSearchParams & URL (RFC 3986 clean-room implementation)
    class URLSearchParams {
        constructor(init) {
            this._entries = [];
            if (typeof init === "string") {
                const raw = init.startsWith("?") ? init.slice(1) : init;
                if (raw.length > 0) {
                    const pairs = raw.split("&");
                    for (let i = 0; i < pairs.length; i++) {
                        if (!pairs[i]) continue;
                        const eq = pairs[i].indexOf("=");
                        const k = eq >= 0 ? pairs[i].slice(0, eq) : pairs[i];
                        const v = eq >= 0 ? pairs[i].slice(eq + 1) : "";
                        this._entries.push([
                            decodeURIComponent(k.replace(/\+/g, " ")),
                            decodeURIComponent(v.replace(/\+/g, " ")),
                        ]);
                    }
                }
            } else if (Array.isArray(init)) {
                for (let i = 0; i < init.length; i++) {
                    this._entries.push([String(init[i][0]), String(init[i][1])]);
                }
            } else if (init && typeof init === "object") {
                const keys = Object.keys(init);
                for (let i = 0; i < keys.length; i++) {
                    this._entries.push([keys[i], String(init[keys[i]])]);
                }
            }
        }
        append(name, value) {
            this._entries.push([String(name), String(value)]);
        }
        delete(name) {
            const k = String(name);
            this._entries = this._entries.filter(function (e) { return e[0] !== k; });
        }
        get(name) {
            const k = String(name);
            for (let i = 0; i < this._entries.length; i++) {
                if (this._entries[i][0] === k) return this._entries[i][1];
            }
            return null;
        }
        getAll(name) {
            const k = String(name);
            const out = [];
            for (let i = 0; i < this._entries.length; i++) {
                if (this._entries[i][0] === k) out.push(this._entries[i][1]);
            }
            return out;
        }
        has(name) {
            return this.get(name) !== null;
        }
        set(name, value) {
            const k = String(name);
            let replaced = false;
            const out = [];
            for (let i = 0; i < this._entries.length; i++) {
                if (this._entries[i][0] === k) {
                    if (!replaced) {
                        out.push([k, String(value)]);
                        replaced = true;
                    }
                } else {
                    out.push(this._entries[i]);
                }
            }
            if (!replaced) out.push([k, String(value)]);
            this._entries = out;
        }
        entries() { return this._entries[Symbol.iterator](); }
        keys() { return this._entries.map(function (e) { return e[0]; })[Symbol.iterator](); }
        values() { return this._entries.map(function (e) { return e[1]; })[Symbol.iterator](); }
        forEach(cb, thisArg) {
            for (let i = 0; i < this._entries.length; i++) {
                cb.call(thisArg, this._entries[i][1], this._entries[i][0], this);
            }
        }
        [Symbol.iterator]() { return this.entries(); }
        toString() {
            return this._entries
                .map(function (e) {
                    return encodeURIComponent(e[0]).replace(/%20/g, "+") + "=" + encodeURIComponent(e[1]).replace(/%20/g, "+");
                })
                .join("&");
        }
    }
    defineConst("URLSearchParams", URLSearchParams);

    class URL {
        constructor(rawUrl, base) {
            let input = String(rawUrl ?? "").trim();
            if (base !== undefined && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(input)) {
                const b = new URL(base);
                if (input.startsWith("//")) {
                    input = b.protocol + input;
                } else if (input.startsWith("/")) {
                    input = b.origin + input;
                } else {
                    const baseDir = b.pathname.replace(/\/[^/]*$/, "/");
                    input = b.origin + baseDir + input;
                }
            }
            const m = /^([a-zA-Z][a-zA-Z0-9+.-]*:)\/\/([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/.exec(input);
            if (!m) {
                throw new TypeError("Invalid URL: " + input);
            }
            this.protocol = m[1].toLowerCase();
            const authority = m[2];
            const atIdx = authority.lastIndexOf("@");
            const hostPort = atIdx >= 0 ? authority.slice(atIdx + 1) : authority;
            let hostname = hostPort;
            let port = "";
            if (hostPort.startsWith("[")) {
                const close = hostPort.indexOf("]");
                hostname = close >= 0 ? hostPort.slice(0, close + 1) : hostPort;
                if (close >= 0 && hostPort[close + 1] === ":") port = hostPort.slice(close + 2);
            } else {
                const colon = hostPort.lastIndexOf(":");
                if (colon >= 0) {
                    hostname = hostPort.slice(0, colon);
                    port = hostPort.slice(colon + 1);
                }
            }
            this.hostname = hostname.toLowerCase();
            this.port = port;
            this.host = port ? this.hostname + ":" + port : this.hostname;
            this.origin = this.protocol + "//" + this.host;
            this.pathname = m[3] || "/";
            this._searchParams = new URLSearchParams(m[4] || "");
            this.hash = m[5] || "";
        }
        get search() {
            const s = this._searchParams.toString();
            return s ? "?" + s : "";
        }
        set search(val) {
            this._searchParams = new URLSearchParams(String(val ?? ""));
        }
        get searchParams() {
            return this._searchParams;
        }
        get href() {
            return this.origin + this.pathname + this.search + this.hash;
        }
        toString() { return this.href; }
        toJSON() { return this.href; }
    }
    defineConst("URL", URL);

    // Web Crypto getRandomValues
    const cryptoObj = {
        getRandomValues: function (typedArray) {
            if (!typedArray || typeof typedArray.byteLength !== "number") {
                throw new TypeError("Expected TypedArray");
            }
            const bytes = utilitiesBridge.randomBytes(typedArray.byteLength);
            const target = new Uint8Array(typedArray.buffer, typedArray.byteOffset, typedArray.byteLength);
            for (let i = 0; i < target.length && i < bytes.length; i++) {
                target[i] = bytes[i] & 0xff;
            }
            return typedArray;
        },
        randomUUID: function () {
            return utilitiesBridge.uuid();
        },
    };
    defineConst("crypto", deepFreeze(cryptoObj));

    const defaultUa = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    defineConst("navigator", deepFreeze({
        userAgent: defaultUa,
        languages: ["en-US", "en"],
        language: "en-US",
        platform: "Linux armv8l",
        vendor: "Google Inc.",
    }));

    function formatArgs(args) {
        const parts = [];
        for (let i = 0; i < args.length; i++) {
            const a = args[i];
            if (typeof a === "object" && a !== null) {
                try { parts.push(__primJsonStringify(a)); } catch (_) { parts.push(String(a)); }
            } else {
                parts.push(String(a));
            }
        }
        return parts.join(" ");
    }

    const consoleObj = deepFreeze({
        log: function () { utilitiesBridge.log(formatArgs(arguments)); },
        info: function () { utilitiesBridge.log("INFO: " + formatArgs(arguments)); },
        debug: function () { utilitiesBridge.log("DEBUG: " + formatArgs(arguments)); },
        warn: function () { utilitiesBridge.log("WARN: " + formatArgs(arguments)); },
        error: function () { utilitiesBridge.log("ERROR: " + formatArgs(arguments)); },
        clear: function () {},
    });
    defineConst("console", consoleObj);
    defineConst("log", consoleObj.log);

    // Plugin initialization & allowEval=false 5-path neutralization
    defineConst("__spatialfinInitPlugin", function (cfg, settings, allowEval) {
        const frozenCfg = deepFreeze(cfg || {});
        const pluginObj = {};
        __primDefineProperty(pluginObj, "config", {
            value: frozenCfg,
            writable: false,
            configurable: false,
            enumerable: true,
        });
        __primDefineProperty(pluginObj, "settings", {
            value: settings || {},
            writable: true,
            configurable: false,
            enumerable: true,
        });
        defineConst("plugin", pluginObj);

        if (typeof globalThis.http !== "undefined") deepFreeze(globalThis.http);
        if (typeof globalThis.bridge !== "undefined") deepFreeze(globalThis.bridge);
        if (typeof globalThis.domParser !== "undefined") deepFreeze(globalThis.domParser);
        if (typeof globalThis.utility !== "undefined") deepFreeze(globalThis.utility);
        if (typeof globalThis.utilities !== "undefined") deepFreeze(globalThis.utilities);
        if (typeof globalThis.browser !== "undefined") deepFreeze(globalThis.browser);

        if (!allowEval) {
            const BlockedFunction = function BlockedFunction() {
                throw new Error("EVAL_DENIED: dynamic Function execution is disabled (allowEval=false)");
            };
            __primDefineProperty(BlockedFunction, Symbol.hasInstance, {
                value: function (v) { return typeof v === "function"; },
                writable: false,
                configurable: false,
                enumerable: false,
            });
            __primFreeze(BlockedFunction);

            const protos = [
                Function.prototype,
                __primGetPrototypeOf(async function () {}),
                __primGetPrototypeOf(function* () {}),
                __primGetPrototypeOf(async function* () {}),
            ];
            for (let i = 0; i < protos.length; i++) {
                try {
                    __primDefineProperty(protos[i], "constructor", {
                        value: BlockedFunction,
                        writable: false,
                        configurable: false,
                        enumerable: false,
                    });
                } catch (_) {}
            }

            try {
                __primDefineProperty(globalThis, "Function", {
                    value: BlockedFunction,
                    writable: false,
                    configurable: false,
                    enumerable: false,
                });
            } catch (_) {}

            try {
                delete globalThis.eval;
            } catch (_) {}
            try {
                __primDefineProperty(globalThis, "eval", {
                    value: __primFreeze(function () {
                        throw new Error("EVAL_DENIED: eval is disabled (allowEval=false)");
                    }),
                    writable: false,
                    configurable: false,
                    enumerable: false,
                });
            } catch (_) {}
        }
    });
})();
