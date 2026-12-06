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

  const documentListeners = {};
  const fakeDocument = {
    visibilityState: "visible",
    listeners: documentListeners,
    getElementById(id) {
      if (!elements.has(id)) {
        elements.set(id, makeFakeElement("div", id));
      }
      return elements.get(id);
    },
    createElement(tag) {
      return makeFakeElement(tag);
    },
    addEventListener(evt, fn) {
      documentListeners[evt] = fn;
    },
    body: makeFakeElement("body"),
  };

  const windowListeners = {};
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
    addEventListener(evt, fn) {
      windowListeners[evt] = fn;
    },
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
    triggerVisibility(state) {
      fakeDocument.visibilityState = state;
      if (typeof documentListeners.visibilitychange === "function") {
        documentListeners.visibilitychange();
      }
    },
    triggerFocus() {
      if (typeof windowListeners.focus === "function") {
        windowListeners.focus();
      }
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
  assert.equal(ui.ctx.usesDexKitCache("com.tencent.weworklocal", ""), true);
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

test("listPackages fallback still probes runtime state badges when pm scan fails", async () => {
  const ui = await createWebUiSandbox();
  const execCalls = [];
  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      execCalls.push(cmd);
      if (cmd.includes("__FOUND__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "com.tencent.mm@0",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("__USER__")) {
        // Simulate pm list packages scan failing so listPackages fallback activates.
        ui.ctx[cbName](1, "", "pm denied");
      } else if (cmd.includes("PS_SNAP")) {
        ui.ctx[cbName](0, "__STATE__:com.tencent.mm@0:1:1\n", "");
      } else {
        ui.ctx[cbName](1, "", "unexpected");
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
  const byKey = new Map(st.compatItems.map((i) => [i.key, i]));
  assert.deepEqual(
    byKey.get("com.tencent.mm@0").badges.map((b) => b.text),
    ["运行中", "已缓存"]
  );
  assert.ok(execCalls.some((c) => !c.includes("__USER__") && c.includes("PS_SNAP")));
});

test("visibilitychange auto-refreshes runtime badges without clobbering unsaved selections", async () => {
  const ui = await createWebUiSandbox();
  let stateOutput = "__STATE__:com.tencent.mm@0:0:0\n";
  const probeCmds = [];

  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      if (cmd.includes("__FOUND__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "com.tencent.mm@0",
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
            "__SYS__",
            stateOutput.trim(),
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("PS_SNAP")) {
        probeCmds.push(cmd);
        ui.ctx[cbName](0, stateOutput, "");
      } else {
        ui.ctx[cbName](0, "", "");
      }
    },
    getPackagesInfo() {
      return JSON.stringify([
        { packageName: "com.tencent.mm", appLabel: "微信" },
        { packageName: "com.tencent.mobileqq", appLabel: "QQ" },
      ]);
    },
  });

  let byKey = new Map(ui.getState().compatItems.map((i) => [i.key, i]));
  assert.deepEqual(
    byKey.get("com.tencent.mm@0").badges.map((b) => b.text),
    []
  );

  // User makes an unsaved selection change before switching away and back.
  ui.evalExpr(`
    selectedSet.add("com.tencent.mobileqq@0");
    updateStatus();
    lastStateRefreshAt = 0;
  `);
  assert.equal(ui.ctx.isDirty(), true);

  stateOutput = "__STATE__:com.tencent.mm@0:1:1\n";
  ui.triggerVisibility("visible");
  await new Promise((r) => setTimeout(r, 20));

  const refreshed = ui.getState();
  byKey = new Map(refreshed.compatItems.map((i) => [i.key, i]));
  assert.deepEqual(
    byKey.get("com.tencent.mm@0").badges.map((b) => b.text),
    ["运行中", "已缓存"]
  );
  assert.ok(refreshed.selectedSet.includes("com.tencent.mobileqq@0"));
  assert.equal(ui.ctx.isDirty(), true);
  assert.equal(probeCmds.length, 1);
  assert.ok(probeCmds[0].includes("PS_SNAP"));
  assert.ok(probeCmds[0].includes("set -f"));
  assert.ok(probeCmds[0].includes("set +f"));
  assert.ok(probeCmds[0].includes("/system/bin/ps"));
  assert.ok(probeCmds[0].includes("/system/bin/pidof"));
});

test("classifyKnown respects package boundaries and auto-prune preserves @all and pid temp suffixes", async () => {
  const ui = await createWebUiSandbox();
  assert.equal(ui.ctx.classifyKnown("com.tencent.mms"), null);
  assert.equal(ui.ctx.classifyKnown("com.tencent.mmkv"), null);
  assert.equal(ui.ctx.classifyKnown("com.tencent.timer"), null);
  assert.equal(ui.ctx.classifyKnown("com.tencent.weworks"), null);
  assert.equal(ui.ctx.classifyKnown("com.tencent.mm.clone").kind, "clone");

  let prunedCmd = "";
  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      if (cmd.includes("__FOUND__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "com.tencent.mm@all",
            "com.removed.app@0",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("__USER__")) {
        ui.ctx[cbName](
          0,
          [
            "__USERMETA__:0:主空间",
            "__USERMETA__:999:分身",
            "__USER__:0",
            "package:com.tencent.mm",
            "__SYS__",
            "__USER__:999",
            "package:com.tencent.mm",
            "__SYS__",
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
      return JSON.stringify([{ packageName: "com.tencent.mm", appLabel: "微信" }]);
    },
  });

  assert.ok(prunedCmd.includes("com.tencent.mm@all"), "auto-prune should preserve @all entries");
  assert.ok(prunedCmd.includes(".tmp.$$"), "temp files should use $$ pid suffix");
  assert.ok(prunedCmd.includes("trap cleanup_tmp EXIT"), "auto-prune should clean temp files on exit");

  const knownApps = ui.evalExpr("KNOWN_APPS");
  assert.equal(knownApps.length, 13);
  const ccccEntry = knownApps.find((a) => a.pkg === "com.tencent.weworklocal");
  assert.equal(ccccEntry?.pkg, "com.tencent.weworklocal");
  assert.equal(ccccEntry?.name, "交建通");
  assert.equal(ui.ctx.classifyKnown("com.tencent.weworklocal").fallbackName, "交建通");
  assert.equal(ui.ctx.classifyKnown("com.tencent.weworklocal.clone").kind, "clone");
});

test("auto-discovers custom WeWork and DingTalk clients via __SIG__ lines", async () => {
  const ui = await createWebUiSandbox();
  let scanCmd = "";
  let savedCmd = "";
  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      if (cmd.includes("__FOUND__")) {
        ui.ctx[cbName](0, "__FOUND__:/data/adb/impad_ultra_scope.conf\n# I'm Pad Ultra Zygisk scope\n", "");
      } else if (cmd.includes("__USER__")) {
        scanCmd = cmd;
        ui.ctx[cbName](
          0,
          [
            "__SIG__:wework:com.sinopec.wecom",
            "__SIG__:wework:com.tencent.weworklocal",
            "__SIG__:dingtalk:com.custom.ding",
            "__SIG__:wework:invalid_pkg",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.sinopec.wecom",
            "package:com.tencent.weworklocal",
            "package:com.custom.ding",
            "__SYS__",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("printf \"OK:%d")) {
        savedCmd = cmd;
        ui.ctx[cbName](0, "OK:1\n", "");
      } else {
        ui.ctx[cbName](0, "", "");
      }
    },
    getPackagesInfo() {
      return JSON.stringify([
        { packageName: "com.sinopec.wecom", appLabel: "石化通" },
        { packageName: "com.tencent.weworklocal", appLabel: "交建通" },
        { packageName: "com.custom.ding", appLabel: "专属钉钉" },
      ]);
    },
  });

  const st = ui.getState();
  const byKey = new Map(st.compatItems.map((i) => [i.key, i]));
  assert.ok(byKey.has("com.sinopec.wecom@0"));
  assert.ok(byKey.has("com.tencent.weworklocal@0"));
  assert.ok(byKey.has("com.custom.ding@0"));
  assert.deepEqual(
    byKey.get("com.sinopec.wecom@0").badges.map((b) => b.text),
    ["企微定制"]
  );
  assert.deepEqual(
    byKey.get("com.custom.ding@0").badges.map((b) => b.text),
    ["钉钉定制"]
  );
  assert.equal(ui.ctx.classifyKnown("com.tencent.weworklocal").kind, "official");
  assert.equal(ui.ctx.classifyKnown("invalid_pkg"), null);
  assert.ok(
    scanCmd.includes("com\\.tencent\\.wework(local)?\\."),
    "dumpsys probe should match both com.tencent.wework and com.tencent.weworklocal activities"
  );
  assert.ok(
    scanCmd.includes("com.tencent.wework.*|com.tencent.weworklocal.*)"),
    "case statement should classify com.tencent.weworklocal.* under wework family"
  );

  ui.ctx.selectCompatibleAll();
  await ui.ctx.saveConfig();
  assert.ok(savedCmd.includes("'com.sinopec.wecom@0'"));
  assert.ok(savedCmd.includes("'com.custom.ding@0'"));
  assert.ok(!savedCmd.includes("detect_entry()"), "detected custom apps should save directly without detect_entry");
});
