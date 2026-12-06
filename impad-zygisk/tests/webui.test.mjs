import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const HTML_PATH = path.resolve(__dirname, "../template/webroot/index.html");

function toHost(val) {
  return val === undefined || val === null ? val : JSON.parse(JSON.stringify(val));
}

function extractInlineScript() {
  const html = fs.readFileSync(HTML_PATH, "utf8");
  const match = html.match(/<script>([\s\S]*)<\/script>/);
  assert.ok(match, "index.html must contain an inline <script> block");
  return match[1];
}

function makeFakeElement(tagName, id = "") {
  const el = {
    tagName,
    id,
    value: "",
    type: "",
    checked: false,
    disabled: false,
    textContent: "",
    innerHTML: "",
    className: "",
    style: {},
    children: [],
    attributes: {},
    listeners: {},
    _classes: new Set(),
    classList: {
      add(...cls) {
        cls.forEach((c) => el._classes.add(c));
      },
      remove(...cls) {
        cls.forEach((c) => el._classes.delete(c));
      },
      toggle(c, force) {
        if (force === undefined) {
          if (el._classes.has(c)) {
            el._classes.delete(c);
            return false;
          }
          el._classes.add(c);
          return true;
        }
        if (force) el._classes.add(c);
        else el._classes.delete(c);
        return force;
      },
      contains(c) {
        return el._classes.has(c);
      },
    },
    setAttribute(k, v) {
      el.attributes[k] = String(v);
    },
    getAttribute(k) {
      return el.attributes[k] ?? null;
    },
    appendChild(child) {
      el.children.push(child);
      return child;
    },
    addEventListener(evt, fn) {
      el.listeners[evt] = fn;
    },
    getBoundingClientRect() {
      return { width: 96, height: 32 };
    },
    focus() {},
    select() {},
  };
  return el;
}

async function createWebUiSandbox(ksuConfig = null) {
  const elements = new Map();
  for (const id of [
    "status-text",
    "banner",
    "diag-panel",
    "diag-text",
    "search-input",
    "sections-root",
    "btn-save",
    "btn-diag",
    "btn-diag-log",
  ]) {
    elements.set(id, makeFakeElement("div", id));
  }

  const fakeDocument = {
    getElementById(id) {
      if (!elements.has(id)) {
        elements.set(id, makeFakeElement("div", id));
      }
      return elements.get(id);
    },
    createElement(tag) {
      return makeFakeElement(tag);
    },
    body: makeFakeElement("body"),
  };

  const sandbox = {
    console,
    Date,
    Math,
    JSON,
    Set,
    Map,
    Array,
    Number,
    String,
    Boolean,
    RegExp,
    Promise,
    Error,
    setTimeout,
    clearTimeout,
    document: fakeDocument,
    navigator: { clipboard: { writeText: async () => {} } },
    requestAnimationFrame: (cb) => cb(),
  };
  sandbox.window = sandbox;
  sandbox.globalThis = sandbox;
  if (ksuConfig) {
    sandbox.ksu = ksuConfig;
  }

  const ctx = vm.createContext(sandbox);
  vm.runInContext(extractInlineScript(), ctx, { filename: "index.html" });
  // Wait for initial loadConfig() microtasks triggered at script bottom.
  await new Promise((r) => setTimeout(r, 15));

  return {
    ctx,
    elements,
    evalExpr(expr) {
      return vm.runInContext(expr, ctx);
    },
    async reloadWithKsu(nextKsu) {
      sandbox.ksu = nextKsu;
      await ctx.loadConfig();
    },
    getState() {
      return toHost(vm.runInContext(
        `({
          selectedSet: [...selectedSet],
          savedBaselineSet: [...savedBaselineSet],
          diagLogEnabled,
          savedDiagLogEnabled,
          compatItems,
          otherItems,
          runtimeStateEntries: [...runtimeStateMap.entries()],
          userMetaEntries: [...userMetaMap.entries()],
          enumeratedUsers: [...enumeratedUsers],
          allUsersEnumerated,
        })`,
        ctx
      ));
    },
  };
}

test("parseScopeLine parses package, user scope, hints, and rejects invalid lines", async () => {
  const ui = await createWebUiSandbox();
  assert.deepEqual(toHost(ui.ctx.parseScopeLine("com.tencent.mm")), {
    pkg: "com.tencent.mm",
    userScope: "all",
    hint: "",
  });
  assert.deepEqual(toHost(ui.ctx.parseScopeLine("com.tencent.mm@0")), {
    pkg: "com.tencent.mm",
    userScope: 0,
    hint: "",
  });
  assert.deepEqual(toHost(ui.ctx.parseScopeLine("com.tencent.mm@999 = WeChat ")), {
    pkg: "com.tencent.mm",
    userScope: 999,
    hint: "wechat",
  });
  assert.deepEqual(toHost(ui.ctx.parseScopeLine("com.custom.wx@ALL")), {
    pkg: "com.custom.wx",
    userScope: "all",
    hint: "",
  });
  assert.equal(ui.ctx.parseScopeLine("invalid_pkg@0"), null);
  assert.equal(ui.ctx.parseScopeLine("com.tencent.mm@bad"), null);
  assert.equal(ui.ctx.parseScopeLine("io.github.ezta23x.impadultra@0"), null);
});

test("formatUserBadge omits redundant User ID while keeping clone/work distinction", async () => {
  const ui = await createWebUiSandbox();
  ui.evalExpr(`
    userMetaMap = new Map([[0, "主空间"], [10, "工作资料"], [999, "分身"]]);
  `);
  assert.equal(ui.ctx.formatUserBadge(0), null);
  assert.equal(ui.ctx.formatUserBadge(10), "工作资料");
  assert.equal(ui.ctx.formatUserBadge(999), "分身");
});

test("usesDexKitCache distinguishes DexKit hosts from no-cache hosts", async () => {
  const ui = await createWebUiSandbox();
  assert.equal(ui.ctx.usesDexKitCache("com.tencent.mm", ""), true);
  assert.equal(ui.ctx.usesDexKitCache("com.alibaba.android.rimet", ""), true);
  assert.equal(ui.ctx.usesDexKitCache("com.alibaba.dingtalk.global", ""), true);
  assert.equal(ui.ctx.usesDexKitCache("com.xunmeng.pinduoduo", ""), true);
  assert.equal(ui.ctx.usesDexKitCache("com.zwfw.YueZhengYi", ""), true);
  assert.equal(ui.ctx.usesDexKitCache("com.tencent.mobileqq", ""), false);
  assert.equal(ui.ctx.usesDexKitCache("com.tencent.tim", ""), false);
  assert.equal(ui.ctx.usesDexKitCache("com.tencent.wework", ""), false);
  assert.equal(ui.ctx.usesDexKitCache("com.xingin.xhs", ""), false);
  assert.equal(ui.ctx.usesDexKitCache("com.custom.app", "qq"), false);
  assert.equal(ui.ctx.usesDexKitCache("com.custom.app", "nodexkit"), false);
});

test("listPackages fallback preserves User 999 entries without mis-pruning", async () => {
  const ui = await createWebUiSandbox();
  let execCalls = [];
  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      execCalls.push(cmd);
      if (cmd.includes("__FOUND__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "# @diag_log=1",
            "com.tencent.mm@0",
            "com.tencent.mm@999",
          ].join("\n"),
          ""
        );
      } else {
        // Simulate ksu.exec failure on pm package scan so fallback runs.
        ui.ctx[cbName](1, "", "exec denied");
      }
    },
    listPackages(kind) {
      return kind === "user" ? JSON.stringify(["com.tencent.mm"]) : "[]";
    },
    getPackagesInfo() {
      return JSON.stringify([{ packageName: "com.tencent.mm", appLabel: "微信" }]);
    },
  });

  const st = ui.getState();
  assert.equal(st.diagLogEnabled, true);
  assert.deepEqual(st.enumeratedUsers, [0]);
  assert.equal(st.allUsersEnumerated, false);
  assert.ok(st.selectedSet.includes("com.tencent.mm@0"));
  assert.ok(st.selectedSet.includes("com.tencent.mm@999"));
  assert.equal(execCalls.some((c) => c.includes("PRUNED_OK")), false);
});

test("auto-prune removes uninstalled app while preserving diag_log directive and renders status badges", async () => {
  const ui = await createWebUiSandbox();
  let prunedCmd = "";

  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      if (cmd.includes("__FOUND__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "# @diag_log=1",
            "com.tencent.mm@0",
            "com.tencent.mobileqq@0",
            "com.alibaba.android.rimet@0",
            "com.removed.app@0",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("__USER__")) {
        ui.ctx[cbName](
          0,
          [
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.tencent.mm",
            "package:com.tencent.mobileqq",
            "package:com.alibaba.android.rimet",
            "__SYS__",
            "__STATE__:com.tencent.mm@0:1:1",
            "__STATE__:com.tencent.mobileqq@0:0:0",
            "__STATE__:com.alibaba.android.rimet@0:1:0",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("PRUNED_OK")) {
        prunedCmd = cmd;
        ui.ctx[cbName](0, "PRUNED_OK\n", "");
      } else {
        ui.ctx[cbName](0, "", "");
      }
    },
    getPackagesInfo() {
      return JSON.stringify([
        { packageName: "com.tencent.mm", appLabel: "微信" },
        { packageName: "com.tencent.mobileqq", appLabel: "QQ" },
        { packageName: "com.alibaba.android.rimet", appLabel: "钉钉" },
      ]);
    },
  });

  const st = ui.getState();
  assert.ok(prunedCmd.includes("# @diag_log=1"), "pruned config must retain # @diag_log=1");
  assert.ok(!st.selectedSet.includes("com.removed.app@0"));
  assert.equal(st.diagLogEnabled, true);
  assert.equal(ui.elements.get("btn-diag-log").textContent, "详细日志: 开");

  const byKey = new Map(st.compatItems.map((i) => [i.key, i]));
  assert.deepEqual(
    byKey.get("com.tencent.mm@0").badges.map((b) => b.text),
    ["运行中", "已缓存"]
  );
  assert.deepEqual(
    byKey.get("com.tencent.mobileqq@0").badges.map((b) => b.text),
    []
  );
  assert.deepEqual(
    byKey.get("com.alibaba.android.rimet@0").badges.map((b) => b.text),
    ["运行中", "未缓存"]
  );

  // Toggling diag log updates button text, badge state, and dirty flag.
  ui.ctx.toggleDiagLog();
  const toggled = ui.getState();
  assert.equal(toggled.diagLogEnabled, false);
  assert.equal(ui.elements.get("btn-diag-log").textContent, "详细日志: 关");
  assert.equal(ui.ctx.isDirty(), true);
});
