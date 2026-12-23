// SpatialFin Clean-Room Native Bridge Wrappers (GPLv3)
(function () {
    "use strict";

    const __parse = __spatialfinParseJson;
    const __stringify = __spatialfinStringifyJson;

    function defineConst(name, value) {
        Object.defineProperty(globalThis, name, {
            value: value,
            writable: false,
            configurable: false,
            enumerable: true,
        });
    }

    function decodeBase64ToArrayBuffer(b64) {
        const raw = atob(b64);
        const bytes = new Uint8Array(raw.length);
        for (let i = 0; i < raw.length; i++) {
            bytes[i] = raw.charCodeAt(i) & 0xff;
        }
        return bytes.buffer;
    }

    function encodeBodyPayload(body) {
        if (body === null || body === undefined) return null;
        if (typeof body === "string") return body;
        if (body instanceof Uint8Array) {
            return "BASE64:" + utility.toBase64(body);
        }
        if (body instanceof ArrayBuffer) {
            return "BASE64:" + utility.toBase64(new Uint8Array(body));
        }
        if (body.buffer instanceof ArrayBuffer) {
            return "BASE64:" + utility.toBase64(new Uint8Array(body.buffer, body.byteOffset || 0, body.byteLength || 0));
        }
        return __stringify(body);
    }

    function parseHttpResponse(respJson) {
        const resp = __parse(respJson);
        if (resp.errorCode) {
            throw new Error(resp.errorCode + ": " + (resp.errorMessage || "HTTP request failed"));
        }
        if (resp.base64 && typeof resp.body === "string") {
            resp.body = decodeBase64ToArrayBuffer(resp.body);
        }
        return resp;
    }

    function createHttpClient(defaultUseAuth) {
        const clientUseAuth = Boolean(defaultUseAuth);
        function doRequest(method, url, body, headers, useAuth) {
            const effectiveAuth = useAuth !== undefined ? Boolean(useAuth) : clientUseAuth;
            const respJson = httpBridge.request(
                String(method).toUpperCase(),
                String(url),
                __stringify(headers || {}),
                encodeBodyPayload(body),
                effectiveAuth
            );
            return parseHttpResponse(respJson);
        }

        const client = {
            requestWithBody: function (method, url, body, headers, useAuth) {
                return doRequest(method, url, body, headers, useAuth);
            },
            request: function (method, url, headers, useAuth) {
                return doRequest(method, url, null, headers, useAuth);
            },
            GET: function (url, headers, useAuth) {
                return doRequest("GET", url, null, headers, useAuth);
            },
            POST: function (url, body, headers, useAuth) {
                return doRequest("POST", url, body, headers, useAuth);
            },
            PUT: function (url, body, headers, useAuth) {
                return doRequest("PUT", url, body, headers, useAuth);
            },
            PATCH: function (url, body, headers, useAuth) {
                return doRequest("PATCH", url, body, headers, useAuth);
            },
            DELETE: function (url, headers, useAuth) {
                return doRequest("DELETE", url, null, headers, useAuth);
            },
            HEAD: function (url, headers, useAuth) {
                return doRequest("HEAD", url, null, headers, useAuth);
            },
            OPTIONS: function (url, headers, useAuth) {
                return doRequest("OPTIONS", url, null, headers, useAuth);
            },
            batch: function () {
                const reqs = [];
                const b = {
                    GET: function (url, headers, useAuth) {
                        reqs.push({ method: "GET", url: String(url), headers: headers || {}, useAuth: useAuth !== undefined ? Boolean(useAuth) : clientUseAuth });
                        return b;
                    },
                    POST: function (url, body, headers, useAuth) {
                        reqs.push({ method: "POST", url: String(url), body: encodeBodyPayload(body), headers: headers || {}, useAuth: useAuth !== undefined ? Boolean(useAuth) : clientUseAuth });
                        return b;
                    },
                    PUT: function (url, body, headers, useAuth) {
                        reqs.push({ method: "PUT", url: String(url), body: encodeBodyPayload(body), headers: headers || {}, useAuth: useAuth !== undefined ? Boolean(useAuth) : clientUseAuth });
                        return b;
                    },
                    PATCH: function (url, body, headers, useAuth) {
                        reqs.push({ method: "PATCH", url: String(url), body: encodeBodyPayload(body), headers: headers || {}, useAuth: useAuth !== undefined ? Boolean(useAuth) : clientUseAuth });
                        return b;
                    },
                    DELETE: function (url, headers, useAuth) {
                        reqs.push({ method: "DELETE", url: String(url), headers: headers || {}, useAuth: useAuth !== undefined ? Boolean(useAuth) : clientUseAuth });
                        return b;
                    },
                    HEAD: function (url, headers, useAuth) {
                        reqs.push({ method: "HEAD", url: String(url), headers: headers || {}, useAuth: useAuth !== undefined ? Boolean(useAuth) : clientUseAuth });
                        return b;
                    },
                    DUMMY: function () {
                        reqs.push({ method: "DUMMY" });
                        return b;
                    },
                    execute: function () {
                        const rawArrayJson = httpBridge.batchExecute(__stringify(reqs));
                        const arr = __parse(rawArrayJson);
                        const out = new Array(arr.length);
                        for (let i = 0; i < arr.length; i++) {
                            const item = arr[i];
                            if (item.errorCode) {
                                throw new Error(item.errorCode + ": " + (item.errorMessage || "Batch HTTP failed"));
                            }
                            if (item.base64 && typeof item.body === "string") {
                                item.body = decodeBase64ToArrayBuffer(item.body);
                            }
                            out[i] = item;
                        }
                        return out;
                    },
                };
                return b;
            },
            socket: function () {
                throw new Error("SOURCE_UNSUPPORTED: WebSocket (http.socket) is not enabled in v1");
            },
        };
        return client;
    }

    const defaultNoAuthClient = createHttpClient(false);
    const defaultAuthClient = createHttpClient(true);
    const http = Object.assign({}, defaultNoAuthClient, {
        newClient: function (useAuth) {
            return createHttpClient(Boolean(useAuth));
        },
        getDefaultClient: function (useAuth) {
            return useAuth ? defaultAuthClient : defaultNoAuthClient;
        },
    });
    defineConst("http", http);

    // DOMParser & full DOMNode wrapper
    function wrapHandle(h) {
        return h ? new DOMNode(h) : null;
    }
    function wrapHandleArray(handles) {
        if (!handles) return [];
        const out = new Array(handles.length);
        for (let i = 0; i < handles.length; i++) out[i] = new DOMNode(handles[i]);
        return out;
    }

    class DOMNode {
        constructor(handle) {
            this.handle = handle;
        }
        querySelector(selector) {
            return wrapHandle(domParserBridge.querySelector(this.handle, String(selector)));
        }
        querySelectorAll(selector) {
            return wrapHandleArray(__parse(domParserBridge.querySelectorAllJson(this.handle, String(selector))));
        }
        getElementsByTagName(tag) {
            return wrapHandleArray(__parse(domParserBridge.getElementsByTagNameJson(this.handle, String(tag))));
        }
        getElementsByClassName(cls) {
            return wrapHandleArray(__parse(domParserBridge.getElementsByClassNameJson(this.handle, String(cls))));
        }
        getElementById(id) {
            return wrapHandle(domParserBridge.getElementById(this.handle, String(id)));
        }
        getAttribute(name) {
            return domParserBridge.getAttribute(this.handle, String(name));
        }
        get attributes() {
            return __parse(domParserBridge.getAttributesJson(this.handle));
        }
        get children() {
            return wrapHandleArray(__parse(domParserBridge.getChildrenJson(this.handle)));
        }
        get childNodes() {
            return wrapHandleArray(__parse(domParserBridge.getChildNodesJson(this.handle)));
        }
        get parentNode() {
            return wrapHandle(domParserBridge.getParent(this.handle));
        }
        get parentElement() {
            return this.parentNode;
        }
        get nextSibling() {
            return wrapHandle(domParserBridge.getNextSibling(this.handle));
        }
        get previousSibling() {
            return wrapHandle(domParserBridge.getPreviousSibling(this.handle));
        }
        get nextElementSibling() {
            return wrapHandle(domParserBridge.getNextElementSibling(this.handle));
        }
        get previousElementSibling() {
            return wrapHandle(domParserBridge.getPreviousElementSibling(this.handle));
        }
        get tagName() {
            return domParserBridge.getTagName(this.handle);
        }
        get nodeName() {
            return domParserBridge.getNodeName(this.handle);
        }
        get nodeType() {
            return domParserBridge.getNodeType(this.handle);
        }
        get className() {
            return this.getAttribute("class") || "";
        }
        get classList() {
            const raw = this.className.trim();
            const list = raw ? raw.split(/\s+/) : [];
            return {
                length: list.length,
                contains: function (c) { return list.indexOf(String(c)) >= 0; },
                item: function (i) { return list[i] ?? null; },
                toString: function () { return raw; },
                [Symbol.iterator]: function () { return list[Symbol.iterator](); },
            };
        }
        get id() {
            return this.getAttribute("id") || "";
        }
        get dataset() {
            const attrs = this.attributes;
            const out = {};
            for (let i = 0; i < attrs.length; i++) {
                const name = attrs[i].name;
                if (name && name.startsWith("data-")) {
                    const camel = name.slice(5).replace(/-([a-z])/g, function (_, ch) { return ch.toUpperCase(); });
                    out[camel] = attrs[i].value;
                }
            }
            return out;
        }
        get textContent() {
            return domParserBridge.getTextContent(this.handle);
        }
        get innerText() {
            return this.textContent;
        }
        get innerHTML() {
            return domParserBridge.getInnerHtml(this.handle);
        }
        get outerHTML() {
            return domParserBridge.getOuterHtml(this.handle);
        }
        dispose() {
            domParserBridge.closeHandle(this.handle);
        }
    }

    class DOMParser {
        parseFromString(html, type) {
            const handle = domParserBridge.parse(String(html ?? ""), String(type || "text/html"));
            return new DOMNode(handle);
        }
    }
    defineConst("DOMParser", DOMParser);
    defineConst("domParser", new DOMParser());

    // Utilities bridge
    function toIntArray(arr) {
        if (!arr) return [];
        let view = arr;
        if (arr instanceof ArrayBuffer) view = new Uint8Array(arr);
        else if (arr.buffer instanceof ArrayBuffer) view = new Uint8Array(arr.buffer, arr.byteOffset || 0, arr.byteLength || 0);
        const out = new Array(view.length || 0);
        for (let i = 0; i < out.length; i++) out[i] = view[i] & 0xff;
        return out;
    }

    const utility = {
        toBase64: function (arr) {
            return utilitiesBridge.toBase64(toIntArray(arr));
        },
        fromBase64: function (str) {
            return new Uint8Array(utilitiesBridge.fromBase64(String(str ?? "")));
        },
        stringToBytes: function (str) {
            return new Uint8Array(utilitiesBridge.stringToBytes(String(str ?? "")));
        },
        bytesToString: function (arr) {
            return utilitiesBridge.bytesToString(toIntArray(arr));
        },
        randomUUID: function () {
            return utilitiesBridge.uuid();
        },
        uuid: function () {
            return utilitiesBridge.uuid();
        },
        md5String: function (str) {
            return utilitiesBridge.md5String(String(str ?? ""));
        },
        sha1: function (str) {
            return utilitiesBridge.sha1(String(str ?? ""));
        },
        sha256: function (str) {
            return utilitiesBridge.sha256(String(str ?? ""));
        },
        hmacSha256: function (key, data) {
            return utilitiesBridge.hmacSha256(String(key ?? ""), String(data ?? ""));
        },
    };
    defineConst("utility", utility);
    defineConst("utilities", {
        uuid: utility.uuid,
        base64Encode: function (s) { return utilitiesBridge.btoa(String(s ?? "")); },
        base64Decode: function (s) { return utilitiesBridge.atob(String(s ?? "")); },
    });

    // Bridge metadata
    const bridge = {
        supportedFeatures: __parse(bridgeMeta.supportedFeaturesJson()),
        isLoggedIn: function () { return Boolean(bridgeMeta.isLoggedIn()); },
        hasPackage: function (name) { return Boolean(bridgeMeta.hasPackage(String(name ?? ""))); },
        getSettings: function () { return __parse(bridgeMeta.getSettingsJson()); },
        setSettings: function () {},
        devSubmit: function (msg) { utilitiesBridge.log("DEV_SUBMIT: " + String(msg ?? "")); },
        toast: function (msg) { utilitiesBridge.log("TOAST: " + String(msg ?? "")); },
        base64Encode: function (s) { return utilitiesBridge.btoa(String(s ?? "")); },
        base64Decode: function (s) { return utilitiesBridge.atob(String(s ?? "")); },
        buildSpecVersion: 2,
        buildPlatform: "android",
        buildVersion: 999,
        throwTest: function () { throw new Error("Bridge test error"); },
    };
    defineConst("bridge", bridge);

    // Optional Headless Browser bridge (returns BROWSER_UNSUPPORTED_ON_TV on TV)
    if (typeof browserBridge !== "undefined") {
        const browser = {
            loadUrl: function (url, options) {
                const res = __parse(browserBridge.loadUrl(String(url ?? ""), __stringify(options || {})));
                if (res.errorCode) throw new Error(res.errorCode + ": " + (res.errorMessage || "Browser load failed"));
                return res;
            },
            evaluateJs: function (script) {
                const res = __parse(browserBridge.evaluateJs(String(script ?? "")));
                if (res.errorCode) throw new Error(res.errorCode + ": " + (res.errorMessage || "Browser eval failed"));
                return res.result;
            },
            close: function () {
                browserBridge.close();
            },
        };
        defineConst("browser", browser);
    }
})();
