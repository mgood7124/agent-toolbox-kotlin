/**
 * dsh 插件界面宿主（浏览器侧垫片）
 *
 * 目标：让**真实的 dsh 插件前端 bundle** 在本 App 的 WebView 里跑起来。
 *
 * dsh 前端是这么工作的：
 *   1. 插件带一个 client.js，里面写 window.__ModuleLoader__.load({id, factory})；
 *   2. factory(require) 被调用时才真正执行，require("react") 从平台的 seed 表取；
 *   3. apply(ctx) 里用 ctx.slots.register(...) 把组件挂到固定位置。
 *
 * 本机没有 dsh 那套外壳，所以这里补齐三样（都不假装）：
 *   · 模块加载器：按 dsh 的语义注册 / materialize；
 *   · React 迷你实现：只实现插件真正用到的 API（实测 6 个）；
 *   · 槽位表：register / inject，并把组件渲染进页面给的容器。
 *
 * ## 为什么自己写 React
 *
 * 实测 dsh-purge 的前端只用了 useState / useEffect / useRef / useCallback /
 * createElement / Component 六个。为这六个引入整套 React（还要配构建链）
 * 不划算；但**必须按真实语义实现**，尤其：
 *   · hooks 的调用顺序必须严格稳定（用下标数组记录，不可跳过）；
 *   · setState 后要重渲染，但同一次渲染里连续 set 要合并；
 *   · useEffect 在 DOM 挂载后才跑，清理函数在卸载/依赖变化前跑。
 * 这几条只要错一条，表现就是「无限重渲染」或「副作用不执行」—— 极难查。
 */
(function (global) {
  "use strict";

  // ───────────────────────── 迷你 React ─────────────────────────

  /**
   * 当前的渲染上下文（同一时刻只渲染一棵树，用全局栈足够）。
   *
   * 这就是 React 里 hooks 依赖的那个「当前 fiber」的极简版：
   * 每个组件实例有自己的 hookStates 数组与游标。
   */
  let currentInstance = null;
  let hookIndex = 0;

  function scheduleRender(instance) {
    if (instance.unmounted || instance.dirty) return;
    instance.dirty = true;
    // 微任务合并：同一次事件里连续 setState 只重渲染一次。
    Promise.resolve().then(function () {
      if (instance.dirty && !instance.unmounted) renderComponentAt(instance);
    });
  }

  function getHook(initial, lazy) {
    const inst = currentInstance;
    if (!inst) throw new Error("Hook 只能在组件函数体内调用");
    const i = hookIndex++;
    if (inst.hooks.length <= i) inst.hooks.push(lazy ? initial() : initial);
    return { value: inst.hooks[i], index: i, inst: inst };
  }

  function setHook(handle, next) {
    const inst = handle.inst;
    if (inst.unmounted) return;
    const prev = inst.hooks[handle.index];
    const value = typeof next === "function" ? next(prev) : next;
    if (Object.is(value, prev)) return;
    inst.hooks[handle.index] = value;
    scheduleRender(inst);
  }

  const React = {
    createElement: createElement,

    useState(initial) {
      const handle = getHook(initial, typeof initial === "function");
      return [handle.value, function (next) { setHook(handle, next); }];
    },

    useRef(initial) {
      const handle = getHook({ current: initial });
      return handle.value;
    },

    useCallback(fn, deps) {
      const handle = getHook({ fn: fn, deps: deps });
      if (!sameDeps(handle.value.deps, deps)) {
        Object.assign(handle.value, { fn: fn, deps: deps });
      }
      return handle.value.fn;
    },

    useMemo(fn, deps) {
      const handle = getHook({ value: undefined, deps: undefined });
      if (!sameDeps(handle.value.deps, deps)) {
        Object.assign(handle.value, { value: fn(), deps: deps });
      }
      return handle.value.value;
    },

    useEffect(fn, deps) {
      // 真实 React 里 effect 在提交后跑；这里记下，等 DOM 更新完再执行。
      const handle = getHook({ deps: undefined, cleanup: undefined });
      handle.inst.effects.add(handle.value);
      handle.inst.pendingEffects.push({ handle: handle, fn: fn, deps: deps });
    },

    Component: function Component(props) {
      this.props = props || {};
      this.state = {};
    },
  };

  React.Component.prototype.setState = function (patch, cb) {
    this.state = Object.assign({}, this.state, typeof patch === "function" ? patch(this.state) : patch);
    if (this.__instance) scheduleRender(this.__instance);
    if (typeof cb === "function") cb();
  };

  function sameDeps(a, b) {
    if (a === undefined || b === undefined) return false;
    if (!Array.isArray(a) || !Array.isArray(b) || a.length !== b.length) return false;
    for (let i = 0; i < a.length; i++) if (!Object.is(a[i], b[i])) return false;
    return true;
  }

  /**
   * createElement：只产出普通描述对象，渲染器再把它变成 DOM。
   *
   * 不解构 props 里的 key / ref（插件没用到），但保留它们不影响渲染。
   */
  function createElement(type, props) {
    const children = [];
    for (let i = 2; i < arguments.length; i++) children.push(arguments[i]);
    const copied = Object.assign({}, props || {});
    if (children.length) copied.children = children.length === 1 ? children[0] : children;
    return { type: type, props: copied, children: children.length ? children : normalizeChildren(copied.children) };
  }

  function normalizeChildren(children) {
    if (children === undefined || children === null) return [];
    return Array.isArray(children) ? children : [children];
  }

  // ───────────────────────── DOM 渲染 ─────────────────────────

  function keyOf(vnode) { return vnode && vnode.props ? vnode.props.key : undefined; }
  function compatible(fiber, vnode) {
    if (!fiber) return false;
    const type = vnode && vnode.type;
    const kind = vnode == null || typeof vnode === "boolean" ? "empty"
      : typeof vnode === "string" || typeof vnode === "number" ? "text"
      : Array.isArray(vnode) ? "fragment"
      : typeof type === "function" ? "component" : "element";
    const expectedType = kind === "fragment" ? Array : (kind === "empty" || kind === "text" ? null : type);
    return fiber.kind === kind && fiber.type === expectedType && fiber.key === keyOf(vnode);
  }

  function reconcile(parent, old, vnode) {
    if (!compatible(old, vnode)) {
      if (old) unmountFiber(old);
      old = null;
    }
    let fiber = old;
    if (vnode == null || typeof vnode === "boolean") {
      if (!fiber) fiber = { kind: "empty", type: null, key: undefined, dom: document.createTextNode("") };
    } else if (typeof vnode === "string" || typeof vnode === "number") {
      if (!fiber) fiber = { kind: "text", type: null, key: undefined, dom: document.createTextNode("") };
      const text = String(vnode);
      if (fiber.dom.nodeValue !== text) fiber.dom.nodeValue = text;
    } else if (Array.isArray(vnode)) {
      if (!fiber) {
        const el = document.createElement("span");
        el.style.display = "contents";
        fiber = { kind: "fragment", type: Array, key: undefined, dom: el, children: [] };
      }
      if (parent && fiber.dom.parentNode !== parent) parent.appendChild(fiber.dom);
      fiber.children = reconcileChildren(fiber.dom, fiber.children || [], vnode);
    } else if (typeof vnode.type === "function") {
      if (!fiber) {
        const el = document.createElement("span");
        el.setAttribute("data-dsh-component", vnode.type.name || "anonymous");
        const inst = { component: vnode.type, props: vnode.props || {}, hooks: [], host: el,
          pendingEffects: [], effects: new Set(), dirty: false, unmounted: false, childFiber: null };
        const isClass = vnode.type.prototype && vnode.type.prototype.setState;
        if (isClass) { inst.classInstance = new vnode.type(vnode.props || {}); inst.classInstance.__instance = inst; }
        fiber = { kind: "component", type: vnode.type, key: keyOf(vnode), dom: el, instance: inst };
      }
      fiber.instance.props = vnode.props || {};
      if (parent && fiber.dom.parentNode !== parent) parent.appendChild(fiber.dom);
      if (fiber.instance.classInstance) fiber.instance.classInstance.props = fiber.instance.props;
      renderComponentAt(fiber.instance);
    } else {
      if (!fiber) fiber = { kind: "element", type: vnode.type, key: keyOf(vnode), dom: document.createElement(vnode.type), children: [], props: {} };
      if (parent && fiber.dom.parentNode !== parent) parent.appendChild(fiber.dom);
      const html = vnode.props && vnode.props.dangerouslySetInnerHTML;
      if (html) {
        fiber.children.forEach(unmountFiber);
        fiber.children = [];
      } else if (fiber.props.dangerouslySetInnerHTML) fiber.dom.textContent = "";
      patchProps(fiber.dom, fiber.props || {}, vnode.props || {});
      fiber.props = vnode.props || {};
      if (!html) fiber.children = reconcileChildren(fiber.dom, fiber.children, vnode.children || normalizeChildren(fiber.props.children));
    }
    if (parent && fiber.dom.parentNode !== parent) parent.appendChild(fiber.dom);
    return fiber;
  }

  function reconcileChildren(parent, oldChildren, nextChildren) {
    const keyed = new Map();
    oldChildren.forEach(function (f, i) { keyed.set(f.key !== undefined ? "$" + f.key : "#" + i, f); });
    const used = new Set();
    const next = [];
    nextChildren.forEach(function (v, i) {
      const key = keyOf(v);
      const lookup = key !== undefined ? "$" + key : "#" + i;
      const prior = keyed.get(lookup) || null;
      if (prior) { used.add(prior); keyed.delete(lookup); }
      next.push(reconcile(parent, prior, v));
    });
    oldChildren.forEach(function (f) { if (!used.has(f)) unmountFiber(f); });
    // 移除由 unmountFiber 负责，只移动顺序变化的节点。
    next.forEach(function (fiber, i) {
      const node = fiber.dom;
      const at = parent.childNodes[i];
      if (at !== node) parent.insertBefore(node, at || null);
    });
    return next;
  }

  function unmountFiber(fiber) {
    if (!fiber) return;
    if (fiber.kind === "component") {
      const inst = fiber.instance;
      if (inst && !inst.unmounted) {
        inst.unmounted = true;
        inst.effects.forEach(function (value) {
          if (value && typeof value.cleanup === "function") {
            try { value.cleanup(); } catch (e) { reportError(e, "effect cleanup"); }
            value.cleanup = undefined;
          }
        });
        if (inst.childFiber) unmountFiber(inst.childFiber);
      }
    }
    (fiber.children || []).forEach(unmountFiber);
    if (fiber.dom && fiber.dom.parentNode) fiber.dom.parentNode.removeChild(fiber.dom);
  }

  function patchProps(el, oldProps, props) {
    for (const k in oldProps) if (k !== "children" && !(k in props)) {
      if (k.startsWith("on") && oldProps[k]) el.removeEventListener(k.slice(2).toLowerCase(), oldProps[k]);
      else if (k === "className") el.removeAttribute("class");
      else if (k !== "key") el.removeAttribute(k);
    }
    for (const k in props) {
      const v = props[k];
      if (k === "children" || k === "key" || Object.is(oldProps[k], v)) continue;
      if (k.startsWith("on")) {
        if (oldProps[k] && oldProps[k] !== v) el.removeEventListener(k.slice(2).toLowerCase(), oldProps[k]);
        if (typeof v === "function" && oldProps[k] !== v) el.addEventListener(k.slice(2).toLowerCase(), v);
      } else if (k === "style" && v && typeof v === "object") {
        for (const oldStyle in (oldProps.style || {})) if (!(oldStyle in v)) el.style[oldStyle] = "";
        for (const name in v) if (!oldProps.style || oldProps.style[name] !== v[name]) el.style[name] = v[name];
      } else if (k === "value" && "value" in el) {
        const text = v == null ? "" : String(v);
        if (el.value !== text) el.value = text;
      } else if (k === "checked" && "checked" in el) {
        el.checked = !!v;
      } else if (k === "dangerouslySetInnerHTML") {
        if (v && v.__html != null && (!oldProps[k] || oldProps[k].__html !== v.__html)) el.innerHTML = String(v.__html);
      } else if (v == null || v === false) el.removeAttribute(k === "className" ? "class" : k);
      else if (k === "className") el.setAttribute("class", String(v));
      else if (typeof v === "boolean") { if (v) el.setAttribute(k, ""); else el.removeAttribute(k); }
      else el.setAttribute(k, String(v));
    }
  }

  /** 更新组件实例；保留兼容子树与 DOM 节点，只更新变化部分。 */
  function renderComponentAt(inst) {
    if (inst.unmounted) return;
    inst.dirty = false;
    inst.pendingEffects = [];

    const prev = currentInstance;
    const prevIdx = hookIndex;
    currentInstance = inst;
    hookIndex = 0;
    let vnode;
    try {
      vnode = inst.classInstance
        ? inst.classInstance.render()
        : inst.component(inst.props);
    } catch (e) {
      reportError(e, "组件渲染失败：" + (inst.component.name || "anonymous"));
      vnode = errorNode(e);
    } finally {
      currentInstance = prev;
      hookIndex = prevIdx;
    }

    inst.childFiber = reconcile(inst.host, inst.childFiber, vnode);

    // DOM 挂载完再跑 effect
    const effects = inst.pendingEffects;
    inst.pendingEffects = [];
    for (const eff of effects) {
      // 依赖没变就不重跑（与 React 语义一致）
      const prevDeps = eff.handle.value.deps;
      eff.handle.value.deps = eff.deps;
      if (sameDeps(prevDeps, eff.deps)) continue;
      if (typeof eff.handle.value.cleanup === "function") {
        try { eff.handle.value.cleanup(); } catch (e) { reportError(e, "effect cleanup"); }
        eff.handle.value.cleanup = undefined;
      }
      try {
        const cleanup = eff.fn();
        if (typeof cleanup === "function") eff.handle.value.cleanup = cleanup;
      } catch (e) {
        reportError(e, "effect 执行失败");
      }
    }
  }

  function errorNode(e) {
    return { type: "pre", props: { style: { color: "#ff8a8a", whiteSpace: "pre-wrap", fontSize: "12px" } },
      children: ["组件出错：\n" + (e && e.stack ? e.stack : String(e))] };
  }

  /** 组件错误不吞掉：打到控制台并在页面上显示一条（不能白屏）。 */
  function reportError(e, where) {
    const msg = where + ": " + (e && e.message ? e.message : String(e));
    if (global.__DSH_UI_ERRORS__) global.__DSH_UI_ERRORS__.push(msg);
    try { console.error("[dsh-ui]", msg, e); } catch (_) {}
  }

  global.__DSH_UI_ERRORS__ = global.__DSH_UI_ERRORS__ || [];

  function disposeEntry(entry) {
    const cell = entry._cell;
    const tree = entry._fiber;
    entry._fiber = entry._cell = null;
    if (tree) unmountFiber(tree);
    if (cell && cell.parentNode) cell.parentNode.removeChild(cell);
  }

  // ───────────────────────── 插件持久化 ─────────────────────────

  /**
   * 按插件划分命名空间的持久化 KV。
   *
   * 为什么要有它：显隐归插件自己管（见槽位表的注释），但「用户上次把它关掉了」
   * 必须活过一次页面重建 —— WebView 的 JS 上下文在切会话、换窗口、池化销毁时会整个重来。
   * 只靠内存变量，插件的「默认打开」就等于「每次进来都弹一次」，用户根本关不掉。
   *
   * 存储落在 localStorage（file:// 页面下 domStorageEnabled 已开），键前缀带插件 id，
   * 插件之间互不可见。默认值由插件自己给，宿主不预设任何一方的偏好。
   *
   * 失败一律静默降级成「不持久化」：隐私模式、配额满、坏 JSON 都不该让界面挂掉。
   */
  function createStore(pluginId) {
    const prefix = "dsh-plugin:" + pluginId + ":";
    const store = {
      get(key, fallback) {
        let raw = null;
        try { raw = global.localStorage.getItem(prefix + key); } catch (e) { return fallback; }
        if (raw === null || raw === undefined) return fallback;
        try {
          const v = JSON.parse(raw);
          return v === undefined || v === null ? fallback : v;
        } catch (e) {
          return fallback;   // 坏数据当没有，不让它污染界面
        }
      },
      set(key, value) {
        try { global.localStorage.setItem(prefix + key, JSON.stringify(value)); } catch (e) { /* 不持久化也能用 */ }
      },
      remove(key) {
        try { global.localStorage.removeItem(prefix + key); } catch (e) { /* 同上 */ }
      },
    };
    /**
     * 一个会自己记住的 useState：语义与 React.useState 一致，
     * 差别只在初值取上次存下的值（没有才用 initial），每次 set 都落盘。
     *
     *   const useOpen = ctx.store.hook('open', false)   // 默认收起，用户改过就记住
     *   const [open, setOpen] = useOpen()
     *
     * initial 只在「还没存过」时生效，所以换默认值要清掉 localStorage 里对应的键。
     */
    store.hook = function (key, initial) {
      const fallback = function () {
        return typeof initial === "function" ? initial() : initial;
      };
      return function useStoredState() {
        const pair = React.useState(function () { return store.get(key, fallback()); });
        const set = function (next) {
          const value = typeof next === "function" ? next(store.get(key, fallback())) : next;
          store.set(key, value);
          pair[1](value);
        };
        return [pair[0], set];
      };
    };
    return store;
  }

  // ───────────────────────── 槽位表 ─────────────────────────

  /**
   * 槽位：dsh 的 ctx.slots。
   *
   * 语义（照上游）：
   *   · register({name, id, order}, renderFn) → 返回 disposer；
   *   · inject(name, fn)：等到该槽位**存在**时再执行 fn（对应 harness 的注入等待）；
   *   · 同一槽位内按 order 升序、再按注册顺序排。
   *
   * 本机的槽位由页面提供容器（见 dsh-ui 页面）；没有容器时不会崩，
   * 只是组件挂不出来 —— 这一点在页面上会明说。
   */
  const slots = {
    items: new Map(),      // name -> [{id, pluginId, order, render, seq}]
    waiting: new Map(),    // name -> [fn]
    seq: 0,
    /**
     * 被用户单独关掉的入口（键 `pluginId|槽位名|入口id`）。
     *
     * 为什么要有：插件一旦 apply，它的侧栏按钮 / 会话头按钮 / 浮层就长在界面上了，
     * 而整插件开关只能全给或全不给 —— 想留红队控制台、只关那个常驻浮窗，做不到。
     * 入口是**插件对外露的脸**，比工具更容易碍事，必须能单独关。
     *
     * 集合由页面从原生拉一次（宿主持久化），变更时再推回来；垫片自己不存盘。
     */
    disabled: new Set(),

    /** 当前正在 boot 的插件 id —— register 时据它认领入口归属。 */
    currentPluginId: "",

    /** 某个入口是否被关掉。pluginId 为空（老 bundle 没走 bootClient）时一律放行。 */
    isDisabled(entry, name) {
      if (!entry || !entry.pluginId) return false;
      return slots.disabled.has(entry.pluginId + "|" + name + "|" + entry.id);
    },

    /** 页面调用：整批覆盖禁用集合（拉新的之后调一次）。 */
    setDisabled(list) {
      slots.disabled = new Set(Array.isArray(list) ? list : []);
      slots.renderAll();
    },

    register(spec, render) {
      const name = spec && spec.name;
      if (!name) throw new Error("slots.register 需要 name");
      const entry = {
        id: spec.id || ("s" + (++slots.seq)),
        // 归属在 register 那一刻记下来：apply 之后 currentPluginId 会变，
        // 事后再查就分不清这条是谁注册的了（多个插件都往同一个槽位挂）。
        pluginId: slots.currentPluginId || "",
        order: typeof spec.order === "number" ? spec.order : 0,
        seq: ++slots.seq,
        render: render,
        label: spec.label,
      };
      const list = slots.items.get(name) || [];
      list.push(entry);
      list.sort(function (a, b) { return (a.order - b.order) || (a.seq - b.seq); });
      slots.items.set(name, list);
      slots.renderInto(name);
      return function () {
        const cur = slots.items.get(name) || [];
        const at = cur.indexOf(entry);
        if (at >= 0) cur.splice(at, 1);
        disposeEntry(entry);
        slots.renderInto(name);
      };
    },

    inject(name, fn) {
      if (slots.items.has(name)) { fn(); return; }
      const list = slots.waiting.get(name) || [];
      // 容器可能在 apply 结束后才出现，回调仍属于原插件。
      list.push({ pluginId: slots.currentPluginId, fn: fn });
      slots.waiting.set(name, list);
    },

    /** 声明某个槽位已经有容器了（页面调用），此前等待的回调此时执行。 */
    declare(name) {
      slots.items.set(name, slots.items.get(name) || []);
      const pending = slots.waiting.get(name) || [];
      slots.waiting.delete(name);
      for (const item of pending) {
        const previous = slots.currentPluginId;
        slots.currentPluginId = item.pluginId;
        try { item.fn(); } catch (e) { reportError(e, "slot inject"); }
        finally { slots.currentPluginId = previous; }
      }
    },

    /** 把某个槽位的所有组件渲染进页面提供的容器里。 */
    renderInto(name) {
      const host = document.querySelector("[data-dsh-slot=\"" + name + "\"]");
      const all = slots.items.get(name) || [];
      if (!host) { all.forEach(disposeEntry); return; }
      // 细粒度：用户关掉的入口在这一层就滤掉 —— 两页（插件界面 / 聊天页）共用本函数，
      // 所以只要在这里滤，两个页面立刻一致，不必各写一遍过滤逻辑。
      const list = all.filter(function (e) { return !slots.isDisabled(e, name); });
      const active = new Set(list);
      all.forEach(function (entry) {
        if (!active.has(entry)) disposeEntry(entry);
      });
      // 注册了但全被关掉：标成 empty，页面据此显示「已全部关闭」而不是空白框。
      if (all.length > 0 && list.length === 0) {
        host.setAttribute("data-dsh-empty", "1");
        host.setAttribute("data-dsh-hidden", String(all.length));
        return;
      }
      host.removeAttribute("data-dsh-hidden");
      if (list.length === 0) {
        host.setAttribute("data-dsh-empty", "1");
        return;
      }
      host.removeAttribute("data-dsh-empty");
      for (const entry of list) {
        //
        // 每一条都要有个**包裹容器**。
        //
        // 为什么：插件大量使用 position:fixed 的浮窗，它的包含块必须是这个槽位框，
        // 而我们没法要求插件改代码。给每条注册项外面套一层 position:relative 的
        // div，fixed 子元素就会相对它定位 —— 安全区的 padding 才管得到。
        //
        // 同时这一层也承载「出错时显示错误节点」，不会因为一个组件崩了整个槽位空白。
        let cell = entry._cell;
        if (!cell || cell.parentNode !== host) {
          disposeEntry(entry);
          cell = document.createElement("div");
          cell.className = "dsh-slot-cell";
          cell.style.position = "relative";
          cell.style.minHeight = "20px";
          if (entry.label) cell.setAttribute("data-label", entry.label);
          entry._cell = cell;
          entry._fiber = null;
        }
        if (cell.parentNode !== host) host.appendChild(cell);
        try {
          const fn = entry.render;
          const vnode = typeof fn === "function" ? fn({}) : fn;
          entry._fiber = reconcile(cell, entry._fiber, vnode);
        } catch (e) {
          reportError(e, "槽位 " + name + " 渲染失败");
          entry._fiber = reconcile(cell, entry._fiber, errorNode(e));
        }
      }
      const desiredCells = list.map(function (entry) { return entry._cell; });
      desiredCells.forEach(function (cell, i) {
        const at = host.children[i];
        if (at !== cell) host.insertBefore(cell, at || null);
      });
    },

    /** 页面渲染后调用：把所有已知槽位重新铺一遍（DOM 被重建过）。 */
    renderAll() {
      for (const name of slots.items.keys()) slots.renderInto(name);
    },

    /**
     * 摘掉某个插件注册的**全部**入口，并重铺受影响的槽位。
     *
     * 这是「禁用插件后 DOM 立刻消失」的唯一手段：renderInto 只负责把条目画进容器，
     * 条目本身不清掉的话，下一次 renderInto（切会话、页面重绘）会把它们原样画回来。
     *
     * 顺带清掉 `data-dsh-empty / data-dsh-hidden` 之外的槽位属性 —— 空槽位会由
     * renderInto 自己判成 empty，不需要这里额外处理。
     */
    dropPlugin(pluginId) {
      if (!pluginId) return 0;
      for (const [name, pending] of slots.waiting) {
        const keep = pending.filter(item => item.pluginId !== pluginId);
        if (keep.length) slots.waiting.set(name, keep);
        else slots.waiting.delete(name);
      }
      let removed = 0;
      for (const name of Array.from(slots.items.keys())) {
        const cur = slots.items.get(name) || [];
        const keep = cur.filter(function (e) { return e.pluginId !== pluginId; });
        if (keep.length !== cur.length) {
          cur.forEach(function (entry) {
            if (entry.pluginId === pluginId) disposeEntry(entry);
          });
          removed += cur.length - keep.length;
          slots.items.set(name, keep);
          slots.renderInto(name);
        }
      }
      return removed;
    },
  };

  // ───────────────────────── 模块加载器 ─────────────────────────

  /** 已注册的工厂：id → factory。 */
  const factories = new Map();
  /** 已 materialize 的导出：id → exports。 */
  const loaded = new Map();
  /** 已 apply 的插件 id（= 前端**注册 id**，破甲是 `dsh-purge`）。 */
  const applied = new Set();

  /**
   * 注册 id → 宿主**包名**（破甲是 `dsh-purge-community`）。
   *
   * 前端里这两个 id **不是一回事**，必须分开存：
   *  · 注册 id 来自 bundle 里 `__ModuleLoader__.load({id})`，是插件自己起的；
   *  · 包名来自 package.json 的 `name`，是宿主 clientBundles() 下发的**唯一寻址键**。
   *
   * 曾经拿两者直接比：clientBundles 给 `dsh-purge-community`，而 applied 里是
   * `dsh-purge`，`alive["dsh-purge"]` 恒为 undefined —— 于是「对账」会认为它已经消失，
   * 把**还活着的**插件前端也卸掉。对账必须在同时知道两边身份的垫片里做。
   */
  const ownerOf = new Map();

  /**
   * 每个插件的清理函数（id → fn[]）。
   *
   * 原来 `disposers` 是 bootClient 的**局部数组**，函数一返回引用就丢了 ——
   * 于是 ctx.effect 承诺的「插件卸载时逆序执行」从来没有存在过，
   * 插件注册的 style 标签、定时器、订阅一旦建立就永久泄漏。
   * 提升成模块级 Map 才能被 unloadClient 真正用上。
   */
  const disposersById = new Map();

  /**
   * 平台 seed 词：factory 里 require("react") 等从这里取。
   *
   * dsh 的 seed 词是外壳提供的模块表；本机只提供插件真正 require 到的那几个。
   * 缺哪个会在 require 时明确报错（不返回空对象假装成功）。
   */
  const seedTable = {
    react: React,
  };

  function makeRequire(fromId) {
    return function require(spec) {
      if (Object.prototype.hasOwnProperty.call(seedTable, spec)) return seedTable[spec];
      if (factories.has(spec)) return materialize(spec);
      throw new Error(
        "require(\"" + spec + "\") 取不到：既不是平台 seed 词，也没有插件注册过它" +
        "（from " + fromId + "）",
      );
    };
  }

  function materialize(id) {
    if (loaded.has(id)) return loaded.get(id);
    const factory = factories.get(id);
    if (!factory) {
      // 报错里带上「已经注册了哪些」：插件注册的 id 常与包名不同
      // （实例：包名 dsh-purge-community，注册 id 是 dsh-purge），
      // 只说「没有注册过 X」会让人以为是 bundle 没加载，实际是 id 对不上。
      const known = Array.from(factories.keys());
      throw new Error(
        "没有注册过这个模块: " + id +
          "（当前已注册: " + (known.length ? known.join(", ") : "无") + "）",
      );
    }
    const module = { exports: {} };
    // 先占位再执行：factory 里循环 require 自己时不会无限递归。
    loaded.set(id, module.exports);
    try {
      const ret = factory(makeRequire(id), module, module.exports);
      // 兼容两种写法：返回 exports，或往 module.exports 上挂。
      const out = ret === undefined ? module.exports : ret;
      loaded.set(id, out);
      return out;
    } catch (e) {
      loaded.delete(id);
      throw e;
    }
  }

  global.__ModuleLoader__ = {
    mode: "live",
    pendingQueue: [],

    load(registration) {
      if (!registration || typeof registration.id !== "string" || typeof registration.factory !== "function") {
        throw new Error("__ModuleLoader__.load 需要 {id, factory}");
      }
      factories.set(registration.id, registration.factory);
    },

    /** 取一个已注册插件的导出（并按需 apply）。 */
    require: materialize,
  };

  /**
   * 把一个插件的 client bundle 跑起来：materialize → apply(ctx)。
   *
   * ctx 只给插件真正需要的：
   *   · effect(fn)：登记清理函数（插件卸载时逆序执行）；
   *   · slots：槽位表；
   *   · store：按插件隔离的持久化 KV（见 createStore），记插件自己的界面偏好；
   *   · 其余任何属性都明确报错，不返回万能桩 ——
   *     桩会让插件以为拿到了服务，然后在下游炸开。
   */
  function bootClient(id, owner) {
    if (applied.has(id)) return { ok: true, already: true };
    const exports = materialize(id);
    if (typeof exports.apply !== "function") {
      return { ok: false, error: "模块 " + id + " 没有导出 apply()" };
    }
    const disposers = [];
    disposersById.set(id, disposers);
    const ctx = {
      effect(fn) {
        const d = fn();
        if (typeof d === "function") disposers.push(d);
        return d;
      },
      slots: slots,
      // 每个插件一份：键前缀带 id，插件之间互不可见。
      // 显隐这种「用户偏好」就该落在这里，而不是每次 apply 都重新猜一个默认值。
      store: createStore(id),
    };
    // 归属：register 时读 currentPluginId（见 slots.register 的注释）。
    // apply 是同步的，finally 一定要还原 —— 否则套娃 boot 时后面那个插件会顶替前面那个的归属。
    const prevPluginId = slots.currentPluginId;
    slots.currentPluginId = id;
    try {
      const ret = exports.apply(ctx);
      if (ret && typeof ret.then === "function") {
        ret.catch(function (e) { reportError(e, "apply 异步失败"); });
      }
      applied.add(id);
    // owner 由调用方（bootAll / 页面）给；拿不到就退回注册 id ——
    // 单插件场景下两者常常不同，但「没有 owner 就不能对账」比「对错账」安全。
    ownerOf.set(id, owner || id);
      // 把插件声明的槽位有内容的先铺一遍
      slots.renderAll();
      return { ok: true, slots: Array.from(slots.items.keys()) };
    } catch (e) {
      reportError(e, "apply 失败: " + id);
      unloadClient(id);
      return { ok: false, error: String(e && e.stack ? e.stack : e) };
    } finally {
      slots.currentPluginId = prevPluginId;
    }
  }

  /**
   * 卸载一个已 apply 的插件（bootClient 的逆操作）。
   *
   * 顺序有讲究：
   *  ① 先逆序跑插件的 effect 清理 —— 它们可能还要读自己注册的槽位/节点；
   *  ② 再摘槽位条目并重铺 —— 这一步才会把插件画出来的 DOM 真正移出文档；
   *  ③ 最后从 applied 移除。
   *
   * @return 被摘掉的槽位条目数（没 apply 过的插件返回 0，幂等）
   */
  function unloadClient(id) {
    if (!id) return 0;
    const ds = disposersById.get(id) || [];
    // 逆序：后注册的清理函数先跑（与 React effect 的清理顺序一致）。
    for (let i = ds.length - 1; i >= 0; i--) {
      try { ds[i](); } catch (e) { reportError(e, "卸载清理 " + id); }
    }
    disposersById.delete(id);
    const removed = slots.dropPlugin(id);
    applied.delete(id);
    ownerOf.delete(id);
    // 工厂与导出也一起丢掉：重新启用时会重新 eval 一份新代码，
    // 留着旧 factory 会让 materialize 拿回旧导出（连带旧的模块级状态）。
    factories.delete(id);
    loaded.delete(id);
    return removed;
  }

  /**
   * 按「当前还活着的宿主包名清单」对齐已 apply 的插件：不在清单里的全部卸载。
   *
   * ## 为什么对账要在这里做
   *
   * 页面手里只有 `clientBundles()` 给的**包名**，而卸载需要**注册 id**；
   * 这层映射只存在于本垫片（见 ownerOf）。让页面自己比会必然比错 ——
   * 真实现场就是那样：两边都是「插件 id」，但一个来自 package.json、一个来自 bundle，
   * 对不上，于是要么误卸活着的、要么永远卸不掉。
   *
   * @param ownerIds 仍然存在的宿主包名数组
   * @return { removed, left } —— 卸载了几个、还有几个活着
   */
  function pruneTo(ownerIds) {
    const alive = new Set(Array.isArray(ownerIds) ? ownerIds : []);
    const doomed = [];
    for (const pair of ownerOf) {
      if (!alive.has(pair[1])) doomed.push(pair[0]);
    }
    for (const id of doomed) {
      try { unloadClient(id); } catch (e) { reportError(e, "对账卸载 " + id); }
    }
    return { removed: doomed.length, left: applied.size };
  }

  // ───────────────────────── 对外 API ─────────────────────────

    /**
     * 一键启动：声明页面里所有槽位容器 → 拉禁用集合 → 逐个 boot 插件 → 重铺。
     *
     * ## 为什么要有它
     *
     * 插件界面页、聊天页、用户自定义页面三处都要做**同一套**启动流程：
     * 取垫片 → 声明槽位 → 拉禁用集合 → 逐个 boot → 重铺。各写一遍必然漂移。
     *
     * 真机现场（2026-12-02）：用户在自定义页面里写了 `<div data-dsh-slot="shell.overlay">`，
     * 结果什么都不显示 —— 因为那一页根本没加载垫片。自定义页面和插件是两座孤岛。
     *
     * ## 零成本
     *
     * 页面里**没有** `[data-dsh-slot]` 容器时立刻返回，不做任何事。
     * 老页面完全不受影响（也就不用给它们加开关）。
     *
     * @param bridges 宿主桥（AppBridge / ChatBridge），需要 clientBundles / clientBundleCode
     * @return {ok, fail, slots, errors} —— 页面可以读它画状态，也可以完全不管
     */
    function bootAll(bridges) {
      const out = { ok: 0, fail: 0, slots: [], errors: [] };
      if (!bridges) return out;

      // ① 声明槽位：页面写了几个容器，就认几个。
      // 必须在 bootClient 之前 —— 插件的 slots.inject 回调要等容器就绪。
      const boxes = document.querySelectorAll("[data-dsh-slot]");
      for (let i = 0; i < boxes.length; i++) {
        const name = boxes[i].getAttribute("data-dsh-slot");
        if (!name) continue;
        try {
          slots.declare(name);
          out.slots.push(name);
        } catch (e) {
          reportError(e, "declareSlot " + name);
        }
      }
      if (out.slots.length === 0) return out;

      // ② 禁用集合：用户关掉的入口不渲染。
      // 老桥没有 disabledSlots 时按「全显示」处理，不报错。
      try {
        const dis = JSON.parse(bridges.disabledSlots ? bridges.disabledSlots() : "{}");
        slots.setDisabled((dis && dis.keys) || []);
      } catch (e) { /* 老桥：全显示 */ }

      // ③ 有哪些插件带前端
      let list;
      try {
        list = JSON.parse(bridges.clientBundles ? bridges.clientBundles() : "{}");
      } catch (e) {
        out.errors.push("插件清单解析失败: " + e);
        return out;
      }
      if (list && list.error) {
        out.errors.push("读插件清单失败: " + list.error);
        return out;
      }
      const all = (list && list.bundles) || [];
      const withClient = all.filter(function (x) { return x.hasClient !== false; });

      // ④ 逐个跑：先 eval 注册工厂，再 bootClient 走 apply。
      for (let j = 0; j < withClient.length; j++) {
        const b = withClient[j];
        let payload;
        try {
          payload = JSON.parse(bridges.clientBundleCode(b.id) || "{}");
        } catch (e) {
          payload = { error: String(e) };
        }
        if (payload.error || !payload.code) {
          out.fail++;
          out.errors.push(b.id + ": " + (payload.error || "空代码"));
          continue;
        }
        try {
          // 包一层 Function：bundle 有自己的作用域，局部 const 不污染页面。
          new Function(payload.code)();
        } catch (e) {
          out.fail++;
          out.errors.push(b.id + " 脚本执行失败: " + e);
          continue;
        }
        // 注册 id 可能不等于插件 id（包名 dsh-purge-community，注册 id dsh-purge）
        const regIds = Array.from(factories.keys());
        const target = regIds.indexOf(b.id) >= 0
          ? b.id
          : (regIds.length === 1 ? regIds[0] : null);
        if (target === null) {
          out.fail++;
          out.errors.push(b.id + ": 注册 id 是 [" + regIds.join(", ") + "]，与插件 id 不同");
          continue;
        }
        try {
          // 第二个参数是**宿主包名**（b.id），与注册 id target 分开记 ——
          // 对账时只有包名可信（clientBundles 的键），卸载时只有注册 id 可用。
          const r = bootClient(target, b.id);
          if (r && r.ok) out.ok++;
          else { out.fail++; out.errors.push(b.id + ": " + (r && r.error)); }
        } catch (e) {
          out.fail++;
          out.errors.push(b.id + " apply 抛错: " + e);
        }
      }

      // ⑤ 重铺：apply 里注册的东西此刻才真正进 DOM。
      try { slots.renderAll(); } catch (e) { reportError(e, "renderAll"); }
      return out;
    }

  // ───────────────────── 插件的 HTTP 路由：fetch 改道（见 installFetchBridge） ─────────────────────

  /**
   * 把「根相对路径」的 fetch（如 /redteam/api）交给宿主代发。
   *
   * 为什么必须做：dsh 插件的 HTTP 路由（ctx.webServer.register）监听在 127.0.0.1 的
   * 随机端口上，而本页是 file:// 打开的 —— 插件前端只写 fetch('/redteam/api')，
   * 会被解析成 file:///redteam/api，被 WebView 判越界拦掉（面板于是永远空着）。
   * 宿主的 dshWebPost(path, body) 在 Kotlin 侧转发，绕开 file:// 源与跨域预检。
   *
   * @param bridges 宿主桥（AppBridge / ChatBridge），要有 dshWebPost
   * @return true = 已装上（或早装过）；false = 这个宿主没有 dshWebPost（老版本）
   */
  function installFetchBridge(bridges) {
    if (global.__dshFetchBridge) return true;
    const bridge = global.DshWebBridge || bridges;
    const asyncPost = bridge && typeof bridge.dshWebPostAsync === "function";
    if (!asyncPost && (!bridges || typeof bridges.dshWebPost !== "function")) return false;
    // 页面重载后旧回执不可命中新页面的第一个请求。
    const page = Date.now().toString(36) + "-" + Math.random().toString(36).slice(2);
    const pending = new Map();
    let seq = 0;
    function finish(id, raw, error) {
      const request = pending.get(id);
      if (!request) return;
      pending.delete(id);
      global.clearTimeout(request.timer);
      if (error) request.reject(error);
      else request.resolve(raw);
    }
    global.__dshWebPostResolve = function (id, raw) { finish(id, raw); };
    function post(url, body) {
      return new Promise(function (resolve, reject) {
        const id = page + "-" + (++seq);
        const timer = global.setTimeout(function () {
          finish(id, null, new Error("插件请求超时，结果未知"));
        }, 30000);
        pending.set(id, { resolve: resolve, reject: reject, timer: timer });
        try {
          if (bridge.dshWebPostAsync(url, body, id) === false) {
            finish(id, null, new Error("插件请求队列已满"));
          }
        } catch (e) { finish(id, null, e); }
      });
    }
    const realFetch = typeof global.fetch === "function" ? global.fetch.bind(global) : null;
    global.fetch = function (input, init) {
      const url = typeof input === "string" ? input : ((input && input.url) || "");
      const isRootRelative = url.charAt(0) === "/" && url.charAt(1) !== "/";
      if (!isRootRelative) {
        if (realFetch) return realFetch(input, init);
        return Promise.reject(new Error("fetch 不可用"));
      }
      const body = init && init.body != null ? String(init.body) : "";
      const send = asyncPost ? post(url, body)
        : Promise.resolve().then(function () { return bridges.dshWebPost(url, body); });
      return send.then(function (raw) {
        let data = null;
        try { data = JSON.parse(raw); } catch (e) { data = null; }
        if (data && data.code === "no_route") {
          if (realFetch) return realFetch(input, init);
          throw new Error(String(data.error || "no route"));
        }
        return bridgeResponse(raw);
      });
    };
    global.__dshFetchBridge = true;
    return true;
  }

  /** 宿主桥的回执 → 最小 Response 形状（插件只用 .json() / .text() / .ok / .status）。 */
  function bridgeResponse(raw) {
    let data = null;
    try { data = JSON.parse(raw); } catch (e) { data = { error: "宿主返回的不是 JSON" }; }
    if (data && data.error) throw new Error(String(data.error));
    const status = Number(data && data.status) || 500;
    const text = data && typeof data.body === "string" ? data.body : "";
    return {
      ok: status >= 200 && status < 300,
      status: status,
      text: function () { return Promise.resolve(text); },
      json: function () {
        return Promise.resolve().then(function () { return JSON.parse(text || "null"); });
      },
    };
  }

  global.DshUiHost = {
    React: React,
    slots: slots,
    /** 建一个按插件隔离的持久化 KV（页面侧排错 / 插件外挂也方便）。 */
    storeOf: function (pluginId) { return createStore(pluginId); },
    bootClient: bootClient,
    /**
     * 卸载一个已 apply 的插件：逆序跑清理函数 → 摘掉它的槽位入口 → 从 applied 移除。
     *
     * 没有它的时候，「禁用插件」只做了宿主那一半：工具注销了、进程停了，
     * 而 WebView 里已经 eval 过的插件前端、注册的槽位、挂上的 style 全都还在 ——
     * 用户看到的就是「插件都关了，浮窗还在」。
     *
     * store **不删**：用户在这个插件里的界面偏好（折叠态、标签页）是他的资产，
     * 重新启用时应该原样回来。
     */
    unload: function (pluginId) { return unloadClient(pluginId); },
    /**
     * 按「还活着的宿主包名」对齐：不在清单里的插件全部卸载（见 pruneTo）。
     *
     * 页面在收到 pluginTopologyChanged 时调它 —— 传 clientBundles() 的 id 数组即可，
     * 不需要知道注册 id 这回事。
     */
    pruneTo: function (ownerIds) { return pruneTo(ownerIds); },
    /** 当前活着的插件**注册 id** 列表（排错用）。 */
    appliedPlugins: function () { return Array.from(applied); },
    /** 当前活着的插件**宿主包名**列表（对账用）。 */
    appliedOwners: function () { return Array.from(ownerOf.values()); },
    errors() { return global.__DSH_UI_ERRORS__.slice(); },
    /** 页面渲染完调用：把槽位重新铺一遍。 */
    refresh() { slots.renderAll(); },
    /** 声明容器就绪（页面里每个 [data-dsh-slot] 都调一次）。 */
    declareSlot(name) { slots.declare(name); },
    /** 已注册的模块 id（排错用）。 */
    modules() { return Array.from(factories.keys()); },
    /** 一键启动（见上面的 bootAll）。 */
    bootAll(bridges) { return bootAll(bridges); },
    /** 见 installFetchBridge：把 /xxx 的 fetch 交给宿主代发（dsh 插件的 HTTP 路由）。 */
    installFetchBridge: installFetchBridge,
    /**
     * 整批设置「被关掉的入口」（键 `pluginId|槽位名|入口id`）。
     *
     * 页面从原生拉一次禁用清单后调它；用户点开关时也调它（先落原生，再更新这里）。
     * 垫片自己不持久化：显隐是用户偏好，权威副本在宿主的偏好存储里。
     */
    setDisabled(list) { slots.setDisabled(list); },
    /**
     * 列出所有已注册的入口（供「插件界面」页画开关列表）。
     *
     * 返回的是**纯数据**：槽位名、入口 id、归属插件、是否已关、标题。
     * 页面拿到就直接遍历画行，不必自己翻 slots.items 的内部结构。
     */
    slotItems() {
      const out = [];
      for (const pair of slots.items) {
        const name = pair[0];
        for (const entry of pair[1]) {
          out.push({
            slot: name,
            id: entry.id,
            pluginId: entry.pluginId || "",
            label: entry.label || "",
            disabled: slots.isDisabled(entry, name),
          });
        }
      }
      return out;
    },
  };
})(window);
