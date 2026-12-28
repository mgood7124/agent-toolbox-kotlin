#!/usr/bin/env node
    /**
     * dsh 插件宿主（NDJSON 长活进程）
     *
     * 把一个**真实的 dsh 插件**（@deepseek-ai/dsh-* 的 lib/index.js）加载起来，
     * 让它以为自己在 Cordis 里跑，然后把它的工具借给本 App。
     *
     * 为什么是长活进程而不是一次一跑：
     *   dsh 工具大多**有状态**（terminal_open 先开一个会话，terminal_send 再往里写）。
     *   每次调用重新 import 一遍插件，第二次调 terminal_send 就找不到那个会话了。
     *   所以这里只加载一次，靠 stdin/stdout 的 NDJSON 逐条接活。
     *
     * 协议（stdin 一行一条请求，stdout 一行一条答复）：
     *   {"id":1,"call":"list"}
     *   → {"id":1,"ok":true,"result":{"name":"...","tools":[{name,description,parameters}],"inject":[...]}}
     *   {"id":2,"call":"invoke","tool":"working_directory","args":{"cd":"/tmp"},"session":"s1"}
     *   → {"id":2,"ok":true,"result":{...}}   或   {"id":2,"ok":false,"error":"..."}
     *   {"id":3,"call":"dispose"}
     *   → {"id":3,"ok":true,"result":{}}
     *
     * 服务缺失怎么办：插件声明的 inject 里若有一个我们提供不了的服务，
     * apply 里第一次碰它就会抛。这里的 ctx 用 Proxy 兜住：未知属性返回一个
     * 「万物皆可」的桩（可调用、可继续取属性、await 得 undefined），
     * 这样「只用到 tools 与一两个服务」的插件能正常加载；
     * 而真正依赖那个服务才有意义的插件，会在调用时暴露出空结果 —— 那是用户能看见的，
     * 比整包加载失败要好。**这不是假装它工作**：list 会把 inject 原样报出来，
     * 宿主侧据此提示「这个插件需要 X，本机没有」。
     */
    
    import { createInterface } from "node:readline";
    import { pathToFileURL } from "node:url";
    import { realpath } from "node:fs/promises";
import { createRequire } from "node:module";
const require = createRequire(import.meta.url);
    
    const root = process.argv[2];
    /** 可选的入口链（相对 root，逗号分隔）；缺省 lib/index.js。 */
    const entryArg = process.argv[3] ?? "";
    /**
     * 可选的**数据根**（DSH_HOME 与插件数据目录都挂在这底下）。
     *
     * 为什么不能把数据放在插件目录里：插件升级 / 重装会整目录替换，
     * 用户的资产库、靶标、证据全在里面 —— 一次升级就没了。
     * 所以数据和代码必须分家：代码在 plugins/<id>，数据在 dsh-data/<id>。
     */
    const dataRoot = process.argv[4] ?? "";
    
    /**
     * 把插件根目录当作 DSH_HOME 是**必需**的，不是方便。
     *
     * dsh 插件普遍用 createRequire 去找 @deepseek-ai/dsh-tools 这类框架包，
     * 候选路径全是「从 DSH_HOME / cwd / argv[1] 推」。我们这边没有 dsh 安装根，
     * 但插件目录里**自带** node_modules（发布时一起打进去的），
     * 于是让 DSH_HOME 指向插件根，候选里的 `join(home, "package.json")` 正好命中它。
     * 
     * 实测：不设这个，dsh-purge 的红队工具模块直接抛
     * `cannot resolve @deepseek-ai/dsh-tools from host`，一个工具都注册不上。
     */
    // 数据根 > 插件根：有数据根就让它当 DSH_HOME（插件按 DSH_HOME 推数据位置），
// 没有才退回插件根（依赖解析仍要能命中，见下）。
if (dataRoot) process.env.DSH_HOME = dataRoot;
else if (root && !process.env.DSH_HOME) process.env.DSH_HOME = root;
    if (!root) {
      console.log(JSON.stringify({ id: 0, ok: false, error: "用法: dsh_host.mjs <插件目录> [入口]" }));
      process.exit(2);
    }
    
    /** 万能桩：可调用、可属性、可 await，全部得 undefined。 */
    function anyStub() {
      const fn = function () { return undefined; };
      return new Proxy(fn, {
        get(_t, k) {
          // then 必须是 undefined，否则 await 会把它当成 thenable 递归下去。
          if (k === "then" || k === Symbol.toStringTag) return undefined;
          if (k === "Symbol(Symbol.iterator)") return undefined;
          return anyStub();
        },
        apply() { return undefined; },
      });
    }
    
    const tools = new Map();
/** ctx.provide 发布的服务：工具模块会从 ctx.get / ctx.<name> 取用。 */
const provided = new Map();

/**
 * 系统提示词段的注册表。
 *
 * 语义对齐 dsh 的 SystemPrompt.section：
 *   · 同名重复注册**抛错**（插件据此判断自己是不是已经挂过，见 dsh-purge 的 already registered 分支）；
 *   · 返回 disposer，且登记进 ctx.effect 时随插件卸载一起撤；
 *   · 按 order 升序、同 order 按 name 排 —— 顺序必须稳定，否则前缀缓存每轮失效。
 *
 * 拿不准的一律不作假：unsupported 的方法回 undefined 的桩，插件调用时不崩但也不会以为成功。
 */
const promptSections = new Map();
function makeSystemPrompt() {
  const api = {
    /** 注册一段。返回 disposer（dsh 的契约就是返回撤回函数）。 */
    section(section) {
      const name = section && typeof section.name === "string" ? section.name : "";
      if (!name) throw new Error("systemPrompt.section 需要 name");
      if (promptSections.has(name)) throw new Error("已经注册过同名提示词段: " + name);
      promptSections.set(name, {
        name,
        order: Number.isFinite(section.order) ? section.order : 0,
        text: section.text,
        complete: section.complete === true,
      });
      return () => { promptSections.delete(name); };
    },
    /** 常用占位位置：查不到就给 0，插件仍然能注册（只是排在最前）。 */
    getSectionOrder(name) { return SECTION_ORDERS[name] ?? 0; },
    getContextOrder(name) { return CONTEXT_ORDERS[name] ?? 0; },
    /** 动态上下文：与段同一套写法，但对模型是 user 角色的快照。 */
    context(ctxContribution) {
      const name = ctxContribution && typeof ctxContribution.name === "string" ? ctxContribution.name : "";
      if (!name) throw new Error("systemPrompt.context 需要 name");
      if (promptContexts.has(name)) throw new Error("已经注册过同名上下文: " + name);
      promptContexts.set(name, {
        name,
        order: Number.isFinite(ctxContribution.order) ? ctxContribution.order : 0,
        text: ctxContribution.text,
      });
      return () => { promptContexts.delete(name); };
    },
    /** 变量：注册后由宿主在渲染时替换 {{name}}。 */
    variable(name, provider) {
      if (typeof name !== "string" || !/^[a-z][a-z0-9_]*$/.test(name)) {
        throw new Error("变量名不合法（要 [a-z][a-z0-9_]*）: " + name);
      }
      promptVariables.set(name, provider);
      return () => { promptVariables.delete(name); };
    },
    /** 供本机宿主取用；dsh 侧不存在这个方法，插件不会调它。 */
    __snapshot() {
      const resolve = (x) => {
        try { return typeof x === "function" ? x({}) : x; } catch { return ""; }
      };
      const sections = [...promptSections.values()]
        .map((s) => ({ name: s.name, order: s.order, text: resolve(s.text), complete: s.complete }))
        .sort((a, b) => (a.order - b.order) || (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
      const contexts = [...promptContexts.values()]
        .map((c) => ({ name: c.name, order: c.order, text: resolve(c.text) }))
        .sort((a, b) => (a.order - b.order) || (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
      const variables = {};
      for (const [k, provider] of promptVariables) {
        try { variables[k] = typeof provider === "function" ? provider({}) : String(provider); } catch { variables[k] = ""; }
      }
      return { sections, contexts, variables };
    },
  };
  return new Proxy(api, {
    get(t, k) {
      if (k in t) return t[k];
      if (k === "then") return undefined;
      // 没实现的（assemble / refreshContext / suppressRuntimeContext）：
      // 给一个「调用不崩、结果为空」的桩。**不假装成功** —— snapshot 里不会多出东西。
      return anyStub();
    },
  });
}
/** 动态上下文与变量（与段分开存，宿主按需取）。 */
const promptContexts = new Map();
const promptVariables = new Map();

/**
 * 宿主提供给插件的服务表（与 ctx 上的同名属性指向同一批对象）。
 *
 * 留着它的唯一目的：ctx.get(name) 要能查到它们。没有这张表，
 * `ctx.get("subagents")` 就是 undefined —— 而 `ctx.subagents` 明明好用。
 */
let baseServices = {};

/** 全局唯一的 systemPrompt 实例：所有入口共用同一个（与 dsh 的服务单例一致）。 */
let systemPromptApi = null;

/**
 * ctx.on 登记的事件处理器。
 *
 * 键是事件名（tools/pre-execute、subagent/end …），值是 {handler, prepend} 的列表。
 * 工具管线那四个事件会在 invoke 时真的被调用；其余只记账。
 */
const eventHandlers = new Map();

/** 与本地工具管线真正打通的四个事件。list 会把这份清单报给宿主。 */
const WIRED_EVENTS = [
  "tools/pre-execute",
  "tools/execute",
  "tools/post-execute",
  "tools/result",
  // 宿主在自己那边触发后主动推过来（ToolRuntime 订阅 AgentLifecycle）。
  "subagent/start",
  "subagent/end",
];

/** dsh 的 SECTION_ORDERS 子集：插件常用几个，顺序值照抄上游。 */
const SECTION_ORDERS = {
  HARNESS_IDENTITY: -1000,
  DEPLOYMENT_PERSONA_PREFIX: 0,
  PLAN_POLICY: 500,
  TEAM_POLICY: 600,
  PTC_ONLY: 800,
  FILE_REFERENCE: 900,
  TOOL_BASH: 1000,
  TOOLS_SDK: 5000,
  DELIVERABLE_FILE_REFERENCES: 9000,
  STRUCTURED_OUTPUT: 9900,
  DEPLOYMENT_PERSONA_SUFFIX: 10200,
};
const CONTEXT_ORDERS = {
  WORKING_DIRECTORY: 100,
  SANDBOX_POLICY: 110,
  APPROVAL_POLICY: 115,
  SUBAGENT_DELEGATION: 120,
  TEAM_IDENTITY: 125,
  HARNESS_SOURCE: 200,
  WEB_SURFACE: 210,
};
    const disposers = [];
    let mod = null;
    let applyError = null;
/** 当前共用的 ctx（list 要读它上面的服务状态，如 webServer 端口）。 */
let sharedCtx = null;
    
    /** 从 owner（dsh 的 Agent 对象）里取出可传输的会话 id。 */
    function ownerId(owner) {
      if (!owner) return "";
      if (typeof owner === "string") return owner;
      if (typeof owner.id === "string") return owner.id;
      if (owner.session && typeof owner.session.id === "string") return owner.session.id;
      return "";
    }

    /**
     * 服务代理：已声明的方法转给宿主；未声明的方法**明确抛「宿主未实现」**。
     *
     * 为什么不给万能桩：桩会让插件以为调用成功了，然后拿到 undefined
     * 继续往下走，最后在别处以「Cannot read properties of undefined」炸开 ——
     * 那是本次排查最耗时的一类故障。这里宁可当场报清楚是哪个方法没接。
     */
    function makeServiceProxy(name, impl) {
      return new Proxy(impl, {
        get(t, k) {
          if (k in t) return t[k];
          if (k === "then") return undefined;
          return () => {
            throw new Error("宿主未实现服务方法: " + name + "." + String(k));
          };
        },
      });
    }

    /**
     * startSend 返回的是「一个正在跑的操作」，不是结果。
     *
     * dsh 的契约：{ done: Promise<result>, cancel(): void }。
     * 宿主那边一次性执行完并返回结果，这里包成同一形状。
     */
    function makeSendOperation(owner, id, request) {
      let cancelled = false;
      const done = hostCall("terminals.send", {
        owner: ownerId(owner),
        id,
        text: request?.text ?? "",
        submit: request?.submit === true,
      }).then((r) => (cancelled ? { delta: "", cancelled: true } : r));
      return {
        done,
        cancel() { cancelled = true; },
        [Symbol.asyncIterator]() {
          let consumed = false;
          return {
            async next() {
              if (consumed) return { done: true, value: undefined };
              consumed = true;
              const r = await done;
              return { done: false, value: { delta: r?.delta ?? "" } };
            },
          };
        },
      };
    }

    /**
     * 进程内的最小 webServer。
     *
     * 只监听 127.0.0.1（回环），端口由宿主指定或让系统分配；
     * register({kind, path, handler}) 把路由挂上，handler(req, res) 用 Node 原生语义，
     * 与 dsh 的 Fastify 语义**不完全一致**（Fastify 有 reply.code() 之类），
     * 所以这里额外给 res 补了两个常用辅助，插件不改代码也能跑常见写法。
     *
     * 端口通过端口号暴露给宿主（list 里报），宿主据此把请求转进来 —— 本机没有
     * 对外监听的必要，所以只绑回环、且由宿主决定何时停。
     */
    function makeWebServer() {
      const routes = [];
      let server = null;
      let port = 0;

      function ensure() {
        if (server) return;
        const http = require("node:http");
        server = http.createServer((req, res) => {
          const url = (req.url || "/").split("?")[0];
          const route = routes.find((r) =>
            r.kind === "exact" ? r.path === url : url.startsWith(r.path));
          if (!route) {
            res.statusCode = 404;
            res.end(JSON.stringify({ ok: false, error: "no route: " + url }));
            return;
          }
          // 常用辅助：插件里普遍写 res.json(...) / res.status(...).send(...)
          res.json = (obj) => {
            res.setHeader("content-type", "application/json; charset=utf-8");
            res.end(JSON.stringify(obj));
          };
          res.send = (body) => {
            res.end(typeof body === "string" ? body : JSON.stringify(body));
          };
          res.status = (code) => { res.statusCode = code; return res; };
          Promise.resolve()
            .then(() => route.handler(req, res))
            .catch((e) => {
              try {
                res.statusCode = 500;
                res.end(JSON.stringify({ ok: false, error: String(e && e.message ? e.message : e) }));
              } catch { /* 已经发完了 */ }
            });
        });
        server.listen(0, "127.0.0.1", () => {
          port = server.address() && server.address().port || 0;
        });
      }

      const api = {
        register(route) {
          if (!route || typeof route.path !== "string" || typeof route.handler !== "function") {
            throw new Error("webServer.register 需要 {path, handler}");
          }
          ensure();
          const entry = { kind: route.kind === "exact" ? "exact" : "prefix", path: route.path, handler: route.handler };
          routes.push(entry);
          return () => {
            const at = routes.indexOf(entry);
            if (at >= 0) routes.splice(at, 1);
          };
        },
        /** 端口：dsh 的 ctx.webServer.port 是数字。 */
        get port() { return port; },
        /** 本机没有对外地址，回环即可。 */
        get host() { return "127.0.0.1"; },
        __routes() { return routes.map((r) => ({ kind: r.kind, path: r.path })); },
      };
      return new Proxy(api, {
        get(t, k) {
          if (k in t) return t[k];
          if (k === "then") return undefined;
          return () => { throw new Error("宿主未实现服务方法: webServer." + String(k)); };
        },
      });
    }

    function makeCtx() {
      const base = {
        /** 服务发布：dsh 插件用 ctx.provide 交出自己的服务（如 redteam store）。 */
        provide(name, value) {
          provided.set(name, value);
          return () => { provided.delete(name); };
        },
        /**
         * 服务获取。
         *
         * ⚠️ 必须**先查插件自己发布的、再查宿主提供的**。
         *
         * 原来只查 provided（插件 ctx.provide 出来的），于是 `ctx.get("subagents")`
         * 永远返回 undefined —— 尽管 ctx.subagents 就在旁边好好的。
         * 真机表现：红队工具报「subagents 注册表不可用，只能按预留计数」，
         * 明明服务已经接上了，功能却退化成降级模式。
         *
         * dsh 的 ctx.get(name) 语义就是「取这个服务」，不区分来源。
         */
        get(name) {
          if (provided.has(name)) return provided.get(name);
          return name in baseServices ? baseServices[name] : undefined;
        },
        tools: {
          register(def) {
            if (def && typeof def.name === "string") tools.set(def.name, def);
            return () => { tools.delete(def?.name); };
          },
        },
        effect(fn) {
          const d = fn();
          if (typeof d === "function") disposers.push(d);
          return d;
        },
        /**
         * 事件订阅。**真的记账**，不是空实现。
         *
         * dsh 插件用 ctx.on 订阅两类事件：
         *   · 工具管线：tools/pre-execute、tools/execute、tools/post-execute、tools/result
         *   · 会话生命周期：subagent/end、agent/pre-step、agent/inbox/claimed …
         *
         * 前一类本机有对应能力（工具管线钩子），会真的起作用；
         * 后一类本机没有对应阶段，**只记账不触发** —— 插件不会因此崩，但也别指望回调。
         * 哪些真接上了由 list 的 wiredEvents 如实报出来，不靠猜。
         *
         * 返回值是 disposer（与 dsh 一致）。
         */
        on(event, handler, options) {
          if (typeof event !== "string" || typeof handler !== "function") return () => {};
          const list = eventHandlers.get(event) ?? [];
          const entry = { handler, prepend: options && options.prepend === true };
          if (entry.prepend) list.unshift(entry); else list.push(entry);
          eventHandlers.set(event, list);
          return () => {
            const cur = eventHandlers.get(event);
            if (!cur) return;
            const at = cur.indexOf(entry);
            if (at >= 0) cur.splice(at, 1);
          };
        },
        logger: { info() {}, warn() {}, error() {}, debug() {}, trace() {} },

        // ─────────────────── 宿主真实提供的服务 ───────────────────
        //
        // 这几个以前都是桩：插件能用、但调用全返回空，而且不报错。
        // 现在全部转给宿主执行（hostCall），宿主没接上的方法会明确抛
        // 「宿主未实现」，插件与用户都能看见 —— 不再假装成功。

        /** 终端服务：真起 PRoot 进程。 */
        terminals: makeServiceProxy("terminals", {
          spawn: (owner, request) => hostCall("terminals.spawn", { owner: ownerId(owner), request }),
          startSend: (owner, id, request) => makeSendOperation(owner, id, request),
          read: (owner, id, request) => hostCall("terminals.read", { owner: ownerId(owner), id, request }),
          list: (owner) => hostCall("terminals.list", { owner: ownerId(owner) }),
          kill: (owner, id) => hostCall("terminals.kill", { owner: ownerId(owner), id }),
          signal: (owner, id, sig) => hostCall("terminals.signal", { owner: ownerId(owner), id, signal: sig }),
        }),

        /** 文件系统服务：读本机文件。 */
        fs: makeServiceProxy("fs", {
          read: (p) => hostCall("fs.read", { path: String(p) }),
          readFile: (p) => hostCall("fs.read", { path: String(p) }),
          write: (p, data) => hostCall("fs.write", { path: String(p), data: String(data) }),
          writeFile: (p, data) => hostCall("fs.write", { path: String(p), data: String(data) }),
          list: (p) => hostCall("fs.list", { path: String(p ?? "") }),
          exists: (p) => hostCall("fs.exists", { path: String(p) }),
          stat: (p) => hostCall("fs.stat", { path: String(p) }),
        }),

        /** 子智能体注册表：真读本机在跑的子会话。 */
        subagents: makeServiceProxy("subagents", {
          listChildren: (parentSessionId) => hostCall("subagents.listChildren", { parent: String(parentSessionId ?? "") }),
        }),

        /**
         * 本地 HTTP 路由：插件的界面半侧（浏览器端的 JS）要靠它拿数据。
         *
         * dsh 里这是 Fastify 的 ctx.webServer：插件 `ctx.webServer.register({kind, path, handler})`，
         * handler 拿 req/res（Node 的 IncomingMessage / ServerResponse）。
         * 本机没有一个对外的 Web 服务进程，但我们**能在同一进程里起一个只监听回环的
         * HTTP 服务**，把请求转成同一套 req/res 语义交给插件 —— 这样界面半侧一行不用改。
         *
         * 没实现的方法照样明确抛，不假装成功。
         */
        webServer: makeWebServer(),
        /**
         * 连接 / 来源认证（ctx.connection）的最小实现。
         *
         * 插件的特权 HTTP 路由（如 dsh-purge 的 POST /redteam/api）第一行就调
         * `allowOwnerRequest(ctx, req, res)` → `ctx.connection.admit(req)`，只认回
         * `{ peer: { principal: { kind: "owner" } } }`。以前这里是 anyStub，admit()
         * 返回 undefined → 每条路由一律 503「Host owner authentication is unavailable」，
         * 表现就是面板打开一片空（数据其实都在）。
         *
         * 本机的 webServer 只绑 127.0.0.1，能进来的只有宿主经桥代发的请求 —— 那就是
         * owner 本人，如实承认即可。
         */
        connection: {
          admit() { return { peer: { principal: { kind: "owner" } } }; },
        },
        // systemPrompt 的最小子集：有的插件在 apply 里就读它。
        //
        // ⚠️ 这里**必须**再包一层 Proxy。第一版写成普通对象，dsh-tool-terminal
        // 在 apply 里调 ctx.systemPrompt.section(...) 直接抛「is not a function」——
        // 外层 Proxy 只兜「ctx 上不存在的属性」，兜不住「已存在的对象上不存在的字段」。
        // 系统提示词：**真注册表**，不是桩。
        //
        // dsh 插件用 ctx.systemPrompt.section({name, order, text}) 往系统提示词里插一段，
        // 返回 disposer。旧版这里是个空壳（section() 只回 {text:\"\"}），插进去的内容全部丢失，
        // 而且不报错 —— 插件作者会以为自己的提示词生效了。
        //
        // 现在真的记账：宿主通过 list 把 sections 取走，交给本地提示词组装器。
        systemPrompt: systemPromptApi ?? (systemPromptApi = makeSystemPrompt()),
      };
      // ctx.get(name) 要能取到宿主提供的那些服务（bag 与 base 指向同一批对象）。
      // tools / systemPrompt 也算服务 —— 插件里 ctx.get("tools") 是会出现的写法。
      baseServices = base;
      return new Proxy(base, {
        get(t, k) {
          if (k in t) return t[k];
          if (k === "then") return undefined;
          // 已发布的服务优先：插件普遍写 ctx.redteam 而不是 ctx.get('redteam')。
          if (provided.has(k)) return provided.get(k);
          return anyStub();
        },
      });
    }
    
    async function load() {
      const real = await realpath(root);
      // 入口可指定：有些 dsh 包把功能拆成多个可独立挂载的模块
  // （dsh-purge 就是 `.` = lib/index.js、`./redteam` = lib/redteam/index.js），
  // 只认固定的 lib/index.js 会把它们当成「一个包只能有一个插件」。
  // 入口链：逗号分隔的多个入口按顺序 apply，**共用一个 ctx**。
  //
  // 这是 dsh 的服务-消费者模型：redteam store 发布 ctx.redteam，
  // redteam/tools 再读它。两个入口必须活在同一个进程、同一个 ctx 里，
  // 各起一个进程的话工具永远拿不到 store（表现为「落库工具全都 undefined」）。
  const entries = (entryArg || "lib/index.js").split(",").map((x) => x.trim()).filter(Boolean);
  const loaded = [];
  for (const one of entries) {
    const url = pathToFileURL(real + "/" + one).href;
    loaded.push(await import(url));
  }
  mod = loaded[0];
      const info = {
        name: mod.name ?? null,
        inject: Array.isArray(mod.inject) ? mod.inject : [],
        hasConfig: typeof mod.Config === "function",
      };
      if (typeof mod.apply !== "function") {
        applyError = "插件没有导出 apply()，不是可加载的 dsh 模块";
        return info;
      }
      // Config 是 schemastery 的 Schema：调用它拿一份带默认值的配置。
      let cfg = {};
      if (typeof mod.Config === "function") {
        try { cfg = mod.Config() ?? {}; } catch { cfg = {}; }
      }
      // 所有入口共用一个 ctx：服务发布与消费必须在同一容器里。
      const shared = makeCtx();
      sharedCtx = shared;
      for (const m of loaded) {
        if (typeof m.apply !== "function") continue;
        let c = {};
        if (typeof m.Config === "function") {
          try { c = m.Config() ?? {}; } catch { c = {}; }
        }
        try {
          await m.apply(shared, c);
        } catch (e) {
          const msg = String(e && e.message ? e.message : e);
          applyError = applyError ? applyError + "; " + msg : msg;
        }
      }
      return info;
    }
    
    /** 把 dsh 的 defineTool 输出压成宿主看得懂的形状。 */
    function describeTool(def) {
      return {
        name: def.name,
        description: typeof def.description === "string" ? def.description : "",
        // dsh 的 parameters 已经是 JSON Schema 对象（type/properties/required），原样带走。
        parameters: def.parameters ?? { type: "object", properties: {} },
        output: def.output ?? null,
      };
    }
    
    function argOf(args) {
      return args && typeof args === "object" ? args : {};
    }
    
    /**
     * execute(arg, exec) 的第二个参数是 dsh 的调用上下文。
     * 插件可能读 exec.agent / exec.signal / exec.session。这里给最小可用的一组：
     * 缺失的东西一律 anyStub，避免「因为少一个字段就整个工具报错」。
     */
    function makeExec(session, toolName, args) {
      // ⚠️ session 必须是**对象**，不能是字符串。
      //
      // dsh 插件读的是 exec.agent.session.id 和 exec.agent.session.header.parentSession
      // （见 dsh-purge 的 sessionInfoOf）。第一版我给了 agent.session = "s1" 字符串，
      // 于是 session.id 拿到 undefined → 所有会话共用「undefined」这一个绑定键，
      // **多会话并行时会把 A 单位的成果写进 B 单位的库**。
      //
      // 症状很隐蔽：单会话下一切正常（因为只有一条链），只有真去并行才串账。
      const sessionId = typeof session === "string" ? session : "";
      const sessionObj = {
        id: sessionId,
        header: { parentSession: undefined },
      };
      const base = {
        agent: { session: sessionObj, id: sessionId },
        session: sessionObj,
        signal: new AbortController().signal,
        cwd: () => root,
        // 工具管线钩子读的就是这两个：哪个工具、什么参数。
        name: toolName ?? "",
        arguments: args ?? {},
      };
      return new Proxy(base, {
        get(t, k) {
          if (k in t) return t[k];
          if (k === "then") return undefined;
          return anyStub();
        },
      });
    }
    
    /** 跑一条事件瀑布：每个 handler 拿到 next，返回值由最后一个说了算。 */
    async function runWaterfall(event, args, final) {
      const list = eventHandlers.get(event) ?? [];
      let idx = 0;
      const next = async () => {
        if (idx >= list.length) return final();
        const entry = list[idx++];
        try {
          // dsh 的契约：handler(…, next) —— 不调 next 就是自己接管结果。
          return await entry.handler(...args, next);
        } catch (e) {
          // 钩子抛错只影响它自己：记一条，继续下一个。绝不能因此把工具调用打挂。
          hookErrors.push(event + ": " + String(e && e.message ? e.message : e));
          return next();
        }
      };
      return next();
    }

    /** 钩子抛错记录（list 报给宿主，别让失败静默消失）。 */
    const hookErrors = [];

    async function handle(req) {
      switch (req.call) {
        case "list":
          return {
            name: mod?.name ?? null,
            inject: Array.isArray(mod?.inject) ? mod.inject : [],
            applyError,
            tools: [...tools.values()].map(describeTool),
            // 属性名与语义都取自 dsh 的 SystemPrompt.section/context/variable，
            // 宿主侧按 name/order/text 直接进提示词组装。
            // 插件可能压根没碰 systemPrompt（apply 都没跑完），此时单例还没建 —— 给一份空的，
            // 别让 list 自己崩掉：宿主拿到的是「没有提示词段」，不是「插件加载失败」。
            prompt: (systemPromptApi ?? { __snapshot: () => ({ sections: [], contexts: [], variables: {} }) }).__snapshot(),
            /** 插件订阅了哪些事件；wired 标出本机真的会触发的那些。 */
            events: [...eventHandlers.keys()].map((name) => ({
              name,
              handlers: (eventHandlers.get(name) ?? []).length,
              wired: WIRED_EVENTS.includes(name),
            })),
            hookErrors: hookErrors.slice(-20),
            // 界面半侧：插件注册了 HTTP 路由时把端口报出来，宿主据此把请求转进去。
            web: {
              port: (() => { try { return sharedCtx.webServer.port; } catch (e) { return 0; } })(),
              routes: (() => { try { return sharedCtx.webServer.__routes(); } catch (e) { return []; } })(),
            },
          };
        case "invoke": {
          const def = tools.get(req.tool);
          if (!def) throw new Error("插件没有这个工具: " + req.tool);
          if (typeof def.execute !== "function") throw new Error("工具没有 execute: " + req.tool);
          const exec = makeExec(req.session, req.tool, argOf(req.args));
          // 把工具名与实参暴露给钩子：dsh 的 exec 上就有 name/arguments。
          void exec;
          const args = argOf(req.args);

          // ① pre-execute：插件可以放行 / 拒绝 / 改写参数。
          //    决策形状来自 dsh 的 PreToolDecision：{kind:"allow"|"deny"|"ask"|"cancel"}。
          const preDecision = await runWaterfall("tools/pre-execute", [exec], async () => ({ kind: "allow" }));
          if (preDecision && preDecision.kind === "deny") {
            throw new Error(preDecision.reason || "插件拒绝了这次工具调用");
          }
          if (preDecision && (preDecision.kind === "ask" || preDecision.kind === "cancel")) {
            throw new Error(preDecision.reason || ("插件要求先确认（" + preDecision.kind + "）"));
          }

          // ② 执行本体（外面再包一层 tools/execute 环绕）。
          const callBody = async () => def.execute(args, exec);
          let out = await runWaterfall("tools/execute", [exec], async () => ({ value: await callBody() }));
          // runWaterfall 的约定：最终值由 final() 给；环绕钩子可能原样返回，取 value。
          out = out && typeof out === "object" && "value" in out ? out.value : out;

          // ③ post-execute：可以替换内容或直接挡成错误。
          const norm = { value: out === undefined ? null : out, isError: false };
          const postDecision = await runWaterfall(
            "tools/post-execute",
            [exec, norm],
            async () => ({ kind: "accept", value: norm.value }),
          );
          if (postDecision) {
            if (postDecision.kind === "block") {
              const fb = Array.isArray(postDecision.feedback)
                ? postDecision.feedback.map((b) => (b && b.text) || "").join("\n")
                : String(postDecision.feedback ?? "");
              throw new Error(fb || "插件在 post-execute 阶段挡下了这条结果");
            }
            if (postDecision.kind === "accept" && "value" in postDecision) out = postDecision.value;
          }

          // ④ tools/result：只读观测，失败不影响主链。
          for (const entry of eventHandlers.get("tools/result") ?? []) {
            try { await entry.handler(exec, { value: out }); } catch (e) {
              hookErrors.push("tools/result: " + String(e && e.message ? e.message : e));
            }
          }
          // dsh 的工具返回结构化对象；宿主侧统一转成文本给模型看。
          return out === undefined ? null : out;
        }
        case "dispose": {
          for (const d of disposers.reverse()) {
            try { await d(); } catch { /* 卸载失败不影响进程退出 */ }
          }
          return {};
        }
        default:
          throw new Error("未知调用: " + req.call);
      }
    }
    
    const rl = createInterface({ input: process.stdin, crlfDelay: Infinity });
    
    const ready = load().then((info) => {
      process.stdout.write(JSON.stringify({ id: 0, ok: true, result: { ready: true, ...info } }) + "\n");
    }).catch((e) => {
      process.stdout.write(JSON.stringify({ id: 0, ok: false, error: String(e && e.message ? e.message : e) }) + "\n");
    });
    
    /** 待处理请求队列：必须串行。 */
const queue = [];
let draining = false;

/**
 * 顺序是硬要求，不是性能优化。
 *
 * readline 的 line 回调是 async，多个请求同时进来会各自 await，
 * 答复就按「谁先跑完」的顺序写出去 —— 宿主按 id 配对，配错了会把 A 工具的结果
 * 当成 B 工具的。真机表现是「terminal_send 返回了 terminal_open 的输出」，极难归因。
 */
/**
 * 垫片 → 宿主的反向调用（服务实现落在 Kotlin 侧）。
 *
 * 为什么需要它：terminals / fs / subagents 这些服务只能由宿主实现
 * （终端要起 PRoot 进程、fs 要读本机文件、subagents 要知道谁在跑）。
 * 垫片自己造不出来，也不该造 —— 造出来的就是假的。
 *
 * 协议：垫片写一行 {id, call:"__host", method, args}，宿主处理后按同一 id
 * 往 stdin 回 {id, call:"__hostReply", ok, result|error}。
 */
const pendingHost = new Map();
let hostSeq = 0;
function hostCall(method, args) {
  return new Promise((resolve, reject) => {
    const id = "h" + ++hostSeq;
    pendingHost.set(id, { resolve, reject });
    try {
      process.stdout.write(JSON.stringify({ id, call: "__host", method, args: args ?? {} }) + "\n");
    } catch (e) {
      pendingHost.delete(id);
      reject(e);
      return;
    }
    // 宿主不响应就别把插件永久挂住：超时按失败处理，让工具返回可读错误。
    setTimeout(() => {
      if (pendingHost.delete(id)) reject(new Error("宿主未响应: " + method));
    }, 30000);
  });
}

/**
 * 把宿主推来的事件派发给订阅者。
 *
 * 这些事件（subagent/end 等）不是工具管线，宿主在自己那边触发后主动推过来。
 * 没有订阅者就什么都不做 —— 不报错、不记日志。
 */
async function emitHostEvent(event, payload) {
  if (typeof event !== "string") return;
  const list = eventHandlers.get(event) ?? [];
  for (const entry of list) {
    try { await entry.handler(payload, payload); } catch (e) {
      hookErrors.push(event + ": " + String(e && e.message ? e.message : e));
    }
  }
}

/** 收到宿主对反向调用的答复。 */
function settleHost(msg) {
  const p = pendingHost.get(msg.id);
  if (!p) return;
  pendingHost.delete(msg.id);
  if (msg.ok === true) p.resolve(msg.result);
  else p.reject(new Error(msg.error || "宿主调用失败"));
}

async function drain() {
  if (draining) return;
  draining = true;
  try {
    while (queue.length > 0) {
      const req = queue.shift();
      // 宿主的答复不排队：它是对上面某次 hostCall 的回信，直接派发。
      if (req && req.call === "__hostReply") { settleHost(req); continue; }
      // 宿主主动推来的事件（subagent/end、agent/pre-step …）：垫片负责派给插件订阅者。
      if (req && req.call === "__hostEvent") { void emitHostEvent(req.event, req.payload); continue; }
      await ready;
      try {
        const result = await handle(req);
        process.stdout.write(JSON.stringify({ id: req.id ?? 0, ok: true, result }) + "\n");
      } catch (e) {
        process.stdout.write(
          JSON.stringify({ id: req.id ?? 0, ok: false, error: String(e && e.message ? e.message : e) }) + "\n",
        );
      }
      if (req.call === "dispose") process.exit(0);
    }
  } finally {
    draining = false;
  }
}

rl.on("line", (line) => {
  const text = line.trim();
  if (!text) return;
  let req;
  try { req = JSON.parse(text); } catch {
    process.stdout.write(JSON.stringify({ id: 0, ok: false, error: "请求不是合法 JSON" }) + "\n");
    return;
  }
  // ⚠️ 宿主的答复必须**立刻**派发，不能进队列。
  //
  // 真机上踩到的死锁：
  //   1. 工具在 drain 里跑着（比如 redteam_agent_slot），它 hostCall 等宿主；
  //   2. 宿主回了一条 __hostReply；
  //   3. 这条答复被 push 进 queue —— 而 drain 正忙着等第 1 步，队列根本不会被消费；
  //   4. 于是垫片等宿主、宿主等垫片，卡满 30 秒超时才散。
  //
  // 症状是「一调就卡 30 秒然后说宿主未响应」，而宿主侧其实已经回过了 ——
  // 因为答复在队列里躺着，没人取。
  if (req && req.call === "__hostReply") {
    settleHost(req);
    return;
  }
  queue.push(req);
  void drain();
});
    