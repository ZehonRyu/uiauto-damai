/*
 * 签名 oracle：挂住大麦自己的签名方法，用它的密钥/上下文给任意 mtop 请求签名。
 *
 * 工作方式：
 *   1. 先让 App 正常发一次请求（进入订单确认页），本脚本捕获一次真实签名调用；
 *   2. 之后 Python 通过 RPC 传入新的 api / v / data，脚本复用同一个签名实现和 this 对象；
 *   3. 返回 x-sign / x-sgext / x-umt / x-mini-wua 等请求头。
 *
 * 只调用 App 自己的签名能力，不在脚本里实现/破解任何算法。
 */

var MAX_STR = 400;
var state = {
    cfg: {},
    hooks: 0,
    last: null,
    requestClassName: null,
    lastCall: null
};

function truncate(value) {
    var text = String(value);
    if (text.length > MAX_STR) return text.slice(0, MAX_STR) + "...<cut>";
    return text;
}

function safe(value) {
    if (value === null || value === undefined) return null;
    try {
        var type = typeof value;
        if (type === "string" || type === "number" || type === "boolean") {
            return truncate(value);
        }
        return truncate(value.toString());
    } catch (e) {
        return "<unprintable:" + e + ">";
    }
}

function log(payload) {
    try {
        send(payload);
    } catch (e) {
        // ignore
    }
}

function hasMethod(obj, name) {
    try {
        return typeof obj[name] === "function";
    } catch (e) {
        return false;
    }
}

function rememberCall(className, methodName, thisObj, args, overload) {
    if (!args || args.length < 1 || args[0] === null || args[0] === undefined) return;
    var arg0 = args[0];
    var requestClassName;
    try {
        requestClassName = String(arg0.getClass().getName());
    } catch (e) {
        return;
    }
    var looksLikeRequest = /request/i.test(requestClassName) || hasMethod(arg0, "setData");
    if (!looksLikeRequest) return;

    state.last = {
        className: className,
        methodName: methodName,
        thisObj: thisObj,
        args: args,
        overload: overload
    };
    state.requestClassName = requestClassName;
    log({
        type: "captured_sign",
        cls: className,
        method: methodName,
        request_class: requestClassName,
        args: Array.prototype.map.call(args, safe)
    });
}

function hookClass(className) {
    var Clazz;
    try {
        Clazz = Java.use(className);
    } catch (e) {
        return 0;
    }
    var methodNames = [];
    try {
        var declared = Clazz.class.getDeclaredMethods();
        for (var i = 0; i < declared.length; i++) {
            methodNames.push(String(declared[i].getName()));
        }
    } catch (e) {
        return 0;
    }
    var count = 0;
    methodNames.forEach(function (methodName) {
        if (!/(getSign|^sign$|getSecurityBodyData|getSecurityBodyDataEx|getWua)/i.test(methodName)) return;
        if (methodName.indexOf("$") >= 0) return;
        if (state.cfg.signClass && className.indexOf(state.cfg.signClass) < 0) return;
        if (state.cfg.signMethod && methodName !== state.cfg.signMethod) return;
        var method;
        try {
            method = Clazz[methodName];
        } catch (e) {
            return;
        }
        if (!method || !method.overloads) return;
        method.overloads.forEach(function (overload) {
            try {
                overload.implementation = function () {
                    var args = arguments;
                    var result = overload.apply(this, args);
                    rememberCall(className, methodName, this, args, overload);
                    return result;
                };
                count++;
                state.hooks++;
            } catch (e) {
                log({ type: "hook_error", cls: className, method: methodName, error: String(e) });
            }
        });
    });
    return count;
}

function hookAll() {
    var classes = [];
    try {
        classes = Java.enumerateLoadedClassesSync();
    } catch (e) {
        log({ type: "error", error: String(e) });
        return;
    }
    var pattern = /(mtopsdk|wireless\.security|securityguard)/i;
    var limit = 160;
    var used = 0;
    classes.forEach(function (name) {
        if (used >= limit) return;
        if (!pattern.test(name)) return;
        var n = hookClass(name);
        if (n > 0) used++;
    });
    log({ type: "hooked", hooks: state.hooks, classes: used });
}

function buildRequest(api, version, data) {
    var className = state.requestClassName || "mtopsdk.mtop.domain.MtopRequest";
    var Clazz;
    try {
        Clazz = Java.use(className);
    } catch (e) {
        throw new Error("找不到请求类 " + className + "：" + e);
    }
    var request = Clazz.$new();
    if (hasMethod(request, "setApi")) request.setApi(api);
    if (hasMethod(request, "setVersion")) request.setVersion(version);
    if (hasMethod(request, "setData")) request.setData(data);
    if (hasMethod(request, "setNeedEcode")) request.setNeedEcode(true);
    if (hasMethod(request, "setNeedSession")) request.setNeedSession(true);
    return request;
}

function javaValue(value) {
    if (value === null || value === undefined) return null;
    try {
        return truncate(value.toString());
    } catch (e) {
        return null;
    }
}

function mapToObject(map) {
    var out = {};
    try {
        var iterator = map.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            out[String(entry.getKey())] = javaValue(entry.getValue());
        }
    } catch (e) {
        return null;
    }
    return out;
}

function fieldsToObject(object) {
    var out = {};
    var clazz;
    try {
        clazz = object.getClass();
    } catch (e) {
        return out;
    }
    var guard = 0;
    while (clazz !== null && guard < 8) {
        guard++;
        var fields;
        try {
            fields = clazz.getDeclaredFields();
        } catch (e) {
            break;
        }
        for (var i = 0; i < fields.length; i++) {
            var field = fields[i];
            try {
                field.setAccessible(true);
                var value = field.get(object);
                if (value !== null) {
                    out[String(field.getName())] = javaValue(value);
                }
            } catch (e) {
                // ignore inaccessible fields
            }
        }
        try {
            clazz = clazz.getSuperclass();
        } catch (e) {
            break;
        }
    }
    return out;
}

function toHeaders(result) {
    if (result === null || result === undefined) return {};
    var raw = null;
    if (typeof result === "string") {
        return { "x-sign": result };
    }
    raw = mapToObject(result);
    if (!raw || Object.keys(raw).length === 0) {
        raw = fieldsToObject(result);
    }
    var headers = {};
    Object.keys(raw).forEach(function (key) {
        var value = raw[key];
        if (value === null || value === undefined || value === "") return;
        var name = key;
        if (/^x[-_]?sign$/i.test(key)) name = "x-sign";
        else if (/^x[-_]?sgext$/i.test(key)) name = "x-sgext";
        else if (/^x[-_]?umt$/i.test(key)) name = "x-umt";
        else if (/^x[-_]?mini[-_]?wua$/i.test(key)) name = "x-mini-wua";
        else if (/^x[-_]?appkey$/i.test(key)) name = "x-appkey";
        else if (/^x[-_]?t$/i.test(key)) name = "x-t";
        else if (/^wua$/i.test(key)) name = "wua";
        headers[name] = String(value);
    });
    return headers;
}

function readDir(path) {
    var File = Java.use("java.io.File");
    var dir = File.$new(path);
    if (!dir.exists()) return {};
    var files = dir.listFiles();
    if (files === null) return {};
    var out = {};
    for (var i = 0; i < files.length; i++) {
        var file = files[i];
        if (!file.isFile()) continue;
        var name = String(file.getName());
        if (!/cookie|login|user|session|mtop|account|token/i.test(name)) continue;
        try {
            var fis = Java.use("java.io.FileInputStream").$new(file);
            var reader = Java.use("java.io.InputStreamReader").$new(fis, "UTF-8");
            var buffered = Java.use("java.io.BufferedReader").$new(reader);
            var builder = Java.use("java.lang.StringBuilder").$new();
            var line;
            while ((line = buffered.readLine()) !== null) {
                builder.append(line).append("\n");
            }
            buffered.close();
            out[name] = truncate(builder.toString());
        } catch (e) {
            out[name] = "<error:" + e + ">";
        }
    }
    return out;
}

rpc.exports = {
    ping: function () {
        return "pong";
    },
    init: function (config) {
        state.cfg = config || {};
        hookAll();
        return { hooks: state.hooks, ready: true };
    },
    state: function () {
        return {
            hooks: state.hooks,
            captured: state.last !== null,
            sign_class: state.last ? state.last.className : null,
            sign_method: state.last ? state.last.methodName : null,
            request_class: state.requestClassName
        };
    },
    sign: function (api, version, data, appKey, authCode) {
        if (state.last === null) {
            return {
                ok: false,
                error: "还没有捕获到 App 的签名调用：请先在手机上进入一次订单确认页"
            };
        }
        var request;
        try {
            request = buildRequest(api, version, data);
        } catch (e) {
            return { ok: false, error: String(e) };
        }
        var args = [];
        for (var i = 0; i < state.last.args.length; i++) args.push(state.last.args[i]);
        args[0] = request;
        if (appKey !== null && appKey !== undefined && appKey !== "" && args.length > 1) {
            args[1] = appKey;
        }
        if (authCode !== null && authCode !== undefined && authCode !== "" && args.length > 2) {
            args[2] = authCode;
        }
        var result;
        try {
            result = state.last.overload.apply(state.last.thisObj, args);
        } catch (e) {
            return { ok: false, error: "调用签名方法失败：" + e };
        }
        var headers = {};
        try {
            headers = toHeaders(result);
        } catch (e) {
            return { ok: false, error: "解析签名结果失败：" + e };
        }
        log({
            type: "signed",
            api: api,
            version: version,
            header_names: Object.keys(headers),
            sign_class: state.last.className
        });
        return {
            ok: true,
            headers: headers,
            sign_class: state.last.className,
            sign_method: state.last.methodName
        };
    },
    cookies: function () {
        var result = {};
        try {
            var CookieManager = Java.use("android.webkit.CookieManager");
            var manager = CookieManager.getInstance();
            ["https://www.damai.cn", "https://m.damai.cn", "https://mtop.damai.cn"].forEach(function (url) {
                try {
                    result[url] = manager.getCookie(url);
                } catch (e) {
                    result[url] = "<error:" + e + ">";
                }
            });
        } catch (e) {
            result["webview"] = "<error:" + e + ">";
        }
        return result;
    },
    prefs: function () {
        return readDir("/data/data/cn.damai/shared_prefs");
    }
};

Java.perform(function () {
    log({ type: "ready", pid: Process.id });
});
