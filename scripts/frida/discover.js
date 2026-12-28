/*
 * 运行时侦察脚本：找出大麦（cn.damai）里 mtop 请求和签名相关的类/方法，
 * 并把真实调用参数打印出来。只读，不修改任何返回值。
 *
 * 用法：
 *   python scripts/frida_bridge.py --probe
 * 然后手动在手机上进入「订单确认页」，脚本会把 API 名、data、签名调用记录下来。
 */

var MAX_STR = 600;
var hooked = 0;
var state = { hookedClasses: {}, signCalls: 0 };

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

function hookOverloads(className, methodName, tag, maxOverloads) {
    var Clazz;
    try {
        Clazz = Java.use(className);
    } catch (e) {
        return 0;
    }
    if (!Clazz[methodName]) return 0;
    var count = 0;
    Clazz[methodName].overloads.forEach(function (overload) {
        if (maxOverloads && count >= maxOverloads) return;
        try {
            overload.implementation = function () {
                var args = [];
                for (var i = 0; i < arguments.length; i++) {
                    args.push(safe(arguments[i]));
                }
                var ret = overload.apply(this, arguments);
                log({
                    type: "call",
                    tag: tag,
                    cls: className,
                    method: methodName,
                    args: args,
                    ret: safe(ret)
                });
                return ret;
            };
            count++;
            hooked++;
        } catch (e) {
            log({ type: "hook_error", cls: className, method: methodName, error: String(e) });
        }
    });
    if (count > 0) state.hookedClasses[className + "#" + methodName] = count;
    return count;
}

function hookRequest() {
    var names = [
        "mtopsdk.mtop.domain.MtopRequest",
        "mtopsdk.mtop.domain.MtopRequest$Builder"
    ];
    names.forEach(function (name) {
        ["setApi", "setVersion", "setData", "setNeedEcode", "setNeedSession"].forEach(function (method) {
            hookOverloads(name, method, "request");
        });
    });
}

function hookSignClasses() {
    var classes = [];
    try {
        classes = Java.enumerateLoadedClassesSync();
    } catch (e) {
        log({ type: "error", where: "enumerateLoadedClassesSync", error: String(e) });
        return;
    }
    var pattern = /(mtopsdk|securityguard|wireless\.security|anetwork|taobao\.wireless)/i;
    var methodPattern = /(sign|securitybody|docmd|wua|umt)/i;
    var limit = 220;
    var used = 0;
    classes.forEach(function (name) {
        if (used >= limit) return;
        if (!pattern.test(name)) return;
        var Clazz;
        try {
            Clazz = Java.use(name);
        } catch (e) {
            return;
        }
        var methods = [];
        try {
            var declared = Clazz.class.getDeclaredMethods();
            for (var i = 0; i < declared.length; i++) {
                methods.push(String(declared[i].getName()));
            }
        } catch (e) {
            return;
        }
        methods.forEach(function (method) {
            if (used >= limit) return;
            if (!methodPattern.test(method)) return;
            if (method.indexOf("$") >= 0) return;
            var n = hookOverloads(name, method, "sign");
            if (n > 0) used++;
        });
    });
    log({ type: "hooked", count: hooked, targets: Object.keys(state.hookedClasses).length });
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
    classes: function (pattern) {
        var re = new RegExp(pattern || "mtop|sign|security|cookie", "i");
        var out = [];
        Java.enumerateLoadedClassesSync().forEach(function (name) {
            if (re.test(name)) out.push(name);
        });
        return out;
    },
    methods: function (className) {
        var out = [];
        try {
            var Clazz = Java.use(className);
            var declared = Clazz.class.getDeclaredMethods();
            for (var i = 0; i < declared.length; i++) {
                out.push(String(declared[i].toString()));
            }
        } catch (e) {
            out.push("<error:" + e + ">");
        }
        return out;
    },
    hook: function () {
        hookRequest();
        hookSignClasses();
        return { hooked: hooked, classes: Object.keys(state.hookedClasses).length };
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
