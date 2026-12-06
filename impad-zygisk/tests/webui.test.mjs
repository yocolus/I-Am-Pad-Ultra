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
  let _innerHTML = "";
  const el = {
    tagName,
    id,
    value: "",
    type: "",
    checked: false,
    disabled: false,
    textContent: "",
    get innerHTML() {
      return _innerHTML;
    },
    set innerHTML(val) {
      _innerHTML = String(val);
      el.children.length = 0;
    },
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

async function createWebUiSandbox(ksuConfig = null, extraGlobals = {}) {
  const elements = new Map();
  for (const id of [
    "status-text",
    "banner",
    "diag-panel",
    "diag-text",
    "search-input",
    "sections-root",
    "btn-select-all",
    "btn-clear",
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
    ...extraGlobals,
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
    async reloadWithKsu(nextKsu, { waitEnrich = true } = {}) {
      sandbox.ksu = nextKsu;
      await ctx.loadConfig();
      if (waitEnrich) {
        await vm.runInContext("bgEnrichPromise", ctx);
      }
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
          initialLoading,
          bgEnrichInFlight,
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
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        // Scope read succeeds, but shell package scan returns empty so listPackages fallback activates.
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "# @diag_log=1",
            "com.tencent.mm@0",
            "com.tencent.mm@999",
            "__SCOPE_END__",
            "__USER__:0",
            "__SYS__",
          ].join("\n"),
          ""
        );
      } else {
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
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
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
            "__SCOPE_END__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.tencent.mm",
            "package:com.tencent.mobileqq",
            "package:com.alibaba.android.rimet",
            "__SYS__",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("PRUNED_OK")) {
        prunedCmd = cmd;
        ui.ctx[cbName](0, "PRUNED_OK\n", "");
      } else if (cmd.includes("PS_SNAP")) {
        ui.ctx[cbName](
          0,
          [
            "__STATE__:com.tencent.mm@0:1:1",
            "__STATE__:com.tencent.mobileqq@0:0:0",
            "__STATE__:com.alibaba.android.rimet@0:1:0",
          ].join("\n"),
          ""
        );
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
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "com.tencent.mm@0",
            "__SCOPE_END__",
            "__USER__:0",
            "__SYS__",
          ].join("\n"),
          ""
        );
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
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "com.tencent.mm@0",
            "__SCOPE_END__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.tencent.mm",
            "package:com.tencent.mobileqq",
            "__SYS__",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("PS_SNAP")) {
        if (!cmd.includes("dumpsys package r")) {
          probeCmds.push(cmd);
        }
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
  assert.ok(probeCmds[0].includes("-w"));
  assert.ok(probeCmds[0].includes("PS_OK=0"));
  assert.ok(probeCmds[0].includes('"$PS_OK" -eq 0'));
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
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "com.tencent.mm@all",
            "com.removed.app@0",
            "__SCOPE_END__",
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
  let phase1Cmd = "";
  let scanCmd = "";
  let savedCmd = "";
  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        phase1Cmd = cmd;
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "__SCOPE_END__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.sinopec.wecom",
            "package:com.tencent.weworklocal",
            "package:com.custom.ding",
            "__SYS__",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("dumpsys package r")) {
        scanCmd = cmd;
        ui.ctx[cbName](
          0,
          [
            "__SIG__:wework:com.sinopec.wecom",
            "__SIG__:wework:com.tencent.weworklocal",
            "__SIG__:dingtalk:com.custom.ding",
            "__SIG__:wework:invalid_pkg",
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
  assert.equal(phase1Cmd.includes("dumpsys package r"), false, "Phase 1 must not block on dumpsys package r");
  assert.ok(
    phase1Cmd.indexOf("cmd user list") < phase1Cmd.indexOf("pm list users"),
    "Phase 1 should prefer faster cmd user list before pm list users"
  );
  assert.ok(
    phase1Cmd.indexOf("cmd package list packages") < phase1Cmd.indexOf("pm list packages"),
    "Phase 1 should prefer faster cmd package list packages before pm list packages"
  );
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

test("progressive two-phase loading shows skeleton during Phase 1 and keeps user edits during Phase 2", async () => {
  const ui = await createWebUiSandbox();
  let resolvePhase1;
  let resolvePhase2;

  const mockKsu = {
    exec(cmd, _opts, cbName) {
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        resolvePhase1 = () => {
          ui.ctx[cbName](
            0,
            [
              "__FOUND__:/data/adb/impad_ultra_scope.conf",
              "# I'm Pad Ultra Zygisk scope",
              "com.tencent.mm@0",
              "__SCOPE_END__",
              "__USERMETA__:0:主空间",
              "__USER__:0",
              "package:com.tencent.mm",
              "package:com.tencent.mobileqq",
              "package:com.sinopec.wecom",
              "__SYS__",
            ].join("\n"),
            ""
          );
        };
      } else if (cmd.includes("dumpsys package r")) {
        resolvePhase2 = () => {
          ui.ctx[cbName](
            0,
            [
              "__SIG__:wework:com.sinopec.wecom",
              "__STATE__:com.tencent.mm@0:1:1",
            ].join("\n"),
            ""
          );
        };
      } else {
        ui.ctx[cbName](0, "", "");
      }
    },
    getPackagesInfo(rawPkgs) {
      const pkgs = JSON.parse(rawPkgs);
      const map = {
        "com.tencent.mm": "微信",
        "com.tencent.mobileqq": "QQ",
        "com.sinopec.wecom": "石化通",
      };
      return JSON.stringify(pkgs.map((p) => ({ packageName: p, appLabel: map[p] || p })));
    },
  };

  const loadPromise = ui.reloadWithKsu(mockKsu, { waitEnrich: false });
  await new Promise((r) => setTimeout(r, 5));

  // During Phase 1: skeleton UI & disabled save button
  assert.equal(ui.getState().initialLoading, true);
  assert.equal(ui.elements.get("btn-save").disabled, true);
  assert.equal(ui.elements.get("btn-save").textContent, "加载中...");
  assert.ok(ui.elements.get("sections-root").children.length >= 2, "skeleton panel + card should render during Phase 1");

  // Complete Phase 1 while holding Phase 2
  resolvePhase1();
  await loadPromise;

  const afterPhase1 = ui.getState();
  assert.equal(afterPhase1.initialLoading, false);
  assert.equal(afterPhase1.bgEnrichInFlight, true);
  assert.equal(ui.elements.get("btn-save").disabled, false);
  assert.ok(afterPhase1.compatItems.some((i) => i.key === "com.tencent.mobileqq@0"));
  assert.ok(ui.elements.get("status-text").textContent.includes("检测状态中"));

  // User toggles QQ during Phase 2 before background enrichment completes
  ui.evalExpr(`
    selectedSet.add("com.tencent.mobileqq@0");
    updateStatus();
  `);
  assert.equal(ui.ctx.isDirty(), true);

  // Complete Phase 2
  resolvePhase2();
  await ui.evalExpr("bgEnrichPromise");

  const afterPhase2 = ui.getState();
  assert.equal(afterPhase2.bgEnrichInFlight, false);
  assert.ok(afterPhase2.selectedSet.includes("com.tencent.mobileqq@0"), "unsaved selection must survive Phase 2 merge");
  assert.equal(ui.ctx.isDirty(), true);
  const byKey = new Map(afterPhase2.compatItems.map((i) => [i.key, i]));
  assert.deepEqual(byKey.get("com.tencent.mm@0").badges.map((b) => b.text), ["运行中", "已缓存"]);
  assert.deepEqual(byKey.get("com.sinopec.wecom@0").badges.map((b) => b.text), ["企微定制"]);
});

test("saveConfig during pending Phase 2 discards stale badges and forces fresh state for remaining apps", async () => {
  const ui = await createWebUiSandbox();
  let resolvePhase2;

  await ui.reloadWithKsu(
    {
      exec(cmd, _opts, cbName) {
        if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
          ui.ctx[cbName](
            0,
            [
              "__FOUND__:/data/adb/impad_ultra_scope.conf",
              "# I'm Pad Ultra Zygisk scope",
              "com.tencent.mm@0",
              "com.tencent.mobileqq@0",
              "__SCOPE_END__",
              "__USERMETA__:0:主空间",
              "__USER__:0",
              "package:com.tencent.mm",
              "package:com.tencent.mobileqq",
              "__SYS__",
            ].join("\n"),
            ""
          );
        } else if (cmd.includes("dumpsys package r")) {
          resolvePhase2 = () => {
            ui.ctx[cbName](
              0,
              [
                "__STATE__:com.tencent.mm@0:1:1",
                "__STATE__:com.tencent.mobileqq@0:0:0",
              ].join("\n"),
              ""
            );
          };
        } else if (cmd.includes("PS_SNAP")) {
          // Forced refresh triggered by saveConfig probes the remaining enabled QQ app
          ui.ctx[cbName](0, "__STATE__:com.tencent.mobileqq@0:1:0\n", "");
        } else if (cmd.includes("printf \"OK:%d")) {
          ui.ctx[cbName](0, "OK:1\n", "");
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
    },
    { waitEnrich: false }
  );

  // User unchecks WeChat and saves while old Phase 2 probe is still in-flight
  ui.evalExpr(`selectedSet.delete("com.tencent.mm@0");`);
  await ui.ctx.saveConfig();

  resolvePhase2();
  await ui.evalExpr("bgEnrichPromise");
  await new Promise((r) => setTimeout(r, 15));

  const st = ui.getState();
  assert.equal(st.savedBaselineSet.includes("com.tencent.mm@0"), false);
  const stateMap = new Map(st.runtimeStateEntries);
  assert.equal(stateMap.has("com.tencent.mm@0"), false, "unchecked app must not resurrect from stale Phase 2");
  assert.deepEqual(
    stateMap.get("com.tencent.mobileqq@0"),
    { running: true, cached: false },
    "remaining enabled app must retain fresh state probed on save"
  );
  const qqItem = st.compatItems.find((i) => i.key === "com.tencent.mobileqq@0");
  assert.deepEqual(qqItem.badges.map((b) => b.text), ["运行中"]);
});

test("promotes system-partition custom WeWork client in Phase 2 and hits localStorage label cache in Phase 1", async () => {
  const store = new Map();
  store.set(
    "impad_pkg_labels_v1",
    JSON.stringify({ "com.cached.other": "缓存应用名" })
  );
  const fakeLocalStorage = {
    getItem(k) {
      return store.has(k) ? store.get(k) : null;
    },
    setItem(k, v) {
      store.set(k, String(v));
    },
  };

  const ui = await createWebUiSandbox(null, { localStorage: fakeLocalStorage });
  const queriedLabelBatches = [];
  let resolvePhase2;

  await ui.reloadWithKsu(
    {
      exec(cmd, _opts, cbName) {
        if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
          ui.ctx[cbName](
            0,
            [
              "__FOUND__:/data/adb/impad_ultra_scope.conf",
              "# I'm Pad Ultra Zygisk scope",
              "__SCOPE_END__",
              "__USERMETA__:0:主空间",
              "__USER__:0",
              "package:com.tencent.mm",
              "package:com.cached.other",
              "__SYS__",
              "package:com.corp.syswecom",
              "package:com.android.settings",
            ].join("\n"),
            ""
          );
        } else if (cmd.includes("dumpsys package r")) {
          resolvePhase2 = () => {
            ui.ctx[cbName](0, "__SIG__:wework:com.corp.syswecom\n", "");
          };
        } else {
          ui.ctx[cbName](0, "", "");
        }
      },
      getPackagesInfo(rawPkgs) {
        const pkgs = JSON.parse(rawPkgs);
        queriedLabelBatches.push(pkgs);
        const labels = {
          "com.tencent.mm": "微信",
          "com.cached.other": "缓存应用名",
          "com.corp.syswecom": "系统企微定制",
        };
        return JSON.stringify(pkgs.map((p) => ({ packageName: p, appLabel: labels[p] || p })));
      },
    },
    { waitEnrich: false }
  );

  const phase1St = ui.getState();
  const cachedOther = phase1St.otherItems.find((i) => i.pkg === "com.cached.other");
  assert.equal(cachedOther?.name, "缓存应用名", "Phase 1 should immediately display cached non-priority label");
  assert.ok(
    !phase1St.compatItems.some((i) => i.pkg === "com.corp.syswecom"),
    "unknown system package should wait for Phase 2 promotion"
  );

  resolvePhase2();
  await ui.evalExpr("bgEnrichPromise");
  const phase2St = ui.getState();
  const sysWecom = phase2St.compatItems.find((i) => i.key === "com.corp.syswecom@0");
  assert.ok(sysWecom, "Phase 2 __SIG__ match should promote system app into compatItems");
  assert.equal(sysWecom.name, "系统企微定制");
  assert.deepEqual(sysWecom.badges.map((b) => b.text), ["企微定制"]);
  assert.equal(
    phase2St.otherItems.some((i) => i.pkg === "com.android.settings"),
    false,
    "unrelated system packages must stay excluded"
  );
  assert.ok(queriedLabelBatches.some((b) => b.includes("com.corp.syswecom")));
});

test("in-flight visibilitychange refresh raced by saveConfig discards stale state and runs queued force refresh", async () => {
  const ui = await createWebUiSandbox();
  let resolveStaleRefresh;
  let refreshCallCount = 0;

  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "com.tencent.mm@0",
            "com.tencent.mobileqq@0",
            "__SCOPE_END__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.tencent.mm",
            "package:com.tencent.mobileqq",
            "__SYS__",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("dumpsys package r")) {
        ui.ctx[cbName](0, "__STATE__:com.tencent.mm@0:0:0\n", "");
      } else if (cmd.includes("PS_SNAP")) {
        refreshCallCount++;
        if (refreshCallCount === 1) {
          resolveStaleRefresh = () => {
            ui.ctx[cbName](
              0,
              [
                "__STATE__:com.tencent.mm@0:1:1",
                "__STATE__:com.tencent.mobileqq@0:0:0",
              ].join("\n"),
              ""
            );
          };
        } else {
          ui.ctx[cbName](0, "__STATE__:com.tencent.mobileqq@0:1:0\n", "");
        }
      } else if (cmd.includes("printf \"OK:%d")) {
        ui.ctx[cbName](0, "OK:1\n", "");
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

  ui.evalExpr("lastStateRefreshAt = 0;");
  ui.triggerVisibility("visible");
  await new Promise((r) => setTimeout(r, 5));
  assert.equal(refreshCallCount, 1);

  // User unchecks WeChat and saves while visibilitychange probe is still pending
  ui.evalExpr(`selectedSet.delete("com.tencent.mm@0");`);
  await ui.ctx.saveConfig();

  resolveStaleRefresh();
  await new Promise((r) => setTimeout(r, 20));

  assert.equal(refreshCallCount, 2, "queued forced refresh should execute after stale in-flight refresh finishes");
  const stateMap = new Map(ui.getState().runtimeStateEntries);
  assert.equal(stateMap.has("com.tencent.mm@0"), false, "stale visibilitychange result must not resurrect unchecked app");
  assert.deepEqual(stateMap.get("com.tencent.mobileqq@0"), { running: true, cached: false });
});

test("fresh 24h localStorage label cache skips re-querying cached apps and immediately persists new priority labels", async () => {
  const store = new Map();
  store.set(
    "impad_pkg_labels_v1",
    JSON.stringify({
      ts: Date.now() - 60_000,
      labels: {
        "com.tencent.mm": "微信",
        "com.cached.other": "缓存应用名",
      },
    })
  );
  const fakeLocalStorage = {
    getItem(k) {
      return store.has(k) ? store.get(k) : null;
    },
    setItem(k, v) {
      store.set(k, String(v));
    },
  };

  const ui = await createWebUiSandbox(null, { localStorage: fakeLocalStorage });
  const queriedPkgs = [];
  let resolvePhase2;

  await ui.reloadWithKsu(
    {
      exec(cmd, _opts, cbName) {
        if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
          ui.ctx[cbName](
            0,
            [
              "__FOUND__:/data/adb/impad_ultra_scope.conf",
              "# I'm Pad Ultra Zygisk scope",
              "__SCOPE_END__",
              "__USERMETA__:0:主空间",
              "__USER__:0",
              "package:com.tencent.mm",
              "package:com.tencent.tim",
              "package:com.cached.other",
              "package:com.new.other",
              "__SYS__",
            ].join("\n"),
            ""
          );
        } else if (cmd.includes("dumpsys package r")) {
          resolvePhase2 = () => ui.ctx[cbName](0, "", "");
        } else {
          ui.ctx[cbName](0, "", "");
        }
      },
      getPackagesInfo(rawPkgs) {
        const pkgs = JSON.parse(rawPkgs);
        queriedPkgs.push(...pkgs);
        const labels = {
          "com.tencent.tim": "TIM",
          "com.new.other": "新安装应用",
        };
        return JSON.stringify(pkgs.map((p) => ({ packageName: p, appLabel: labels[p] || p })));
      },
    },
    { waitEnrich: false }
  );

  // Immediately after Phase 1 (before Phase 2 finishes), priority missing label ("com.tencent.tim") must already be saved!
  const persistedPhase1 = JSON.parse(store.get("impad_pkg_labels_v1"));
  assert.equal(persistedPhase1.labels["com.tencent.tim"], "TIM");
  assert.equal(persistedPhase1.labels["com.cached.other"], "缓存应用名");

  resolvePhase2();
  await ui.evalExpr("bgEnrichPromise");

  assert.equal(queriedPkgs.includes("com.tencent.mm"), false, "fresh cached priority app should not be re-queried");
  assert.equal(queriedPkgs.includes("com.cached.other"), false, "fresh cached non-priority app should not be re-queried");
  assert.equal(queriedPkgs.includes("com.tencent.tim"), true);
  assert.equal(queriedPkgs.includes("com.new.other"), true);

  const persistedFinal = JSON.parse(store.get("impad_pkg_labels_v1"));
  assert.equal(persistedFinal.labels["com.new.other"], "新安装应用");
});

test("fallback split without __SCOPE_END__ preserves the first __USER__ marker line", async () => {
  const ui = await createWebUiSandbox();
  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        // Deliberately omit __SCOPE_END__ to exercise fallback split
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "com.tencent.mm@10",
            "__USER__:10",
            "package:com.tencent.mm",
            "__SYS__",
          ].join("\n"),
          ""
        );
      } else {
        ui.ctx[cbName](0, "", "");
      }
    },
    getPackagesInfo() {
      return JSON.stringify([{ packageName: "com.tencent.mm", appLabel: "微信" }]);
    },
  });

  const st = ui.getState();
  assert.ok(st.compatItems.some((i) => i.key === "com.tencent.mm@10"), "first __USER__:10 marker must not be sliced off");
  assert.equal(st.compatItems.some((i) => i.key === "com.tencent.mm@0"), false);
});

test("shared cacheState preserves freshly written TTL when Phase 2 promotes system packages after label tasks", async () => {
  const store = new Map();
  const fakeLocalStorage = {
    getItem(k) {
      return store.has(k) ? store.get(k) : null;
    },
    setItem(k, v) {
      store.set(k, String(v));
    },
  };
  const ui = await createWebUiSandbox(null, { localStorage: fakeLocalStorage });

  // Sub-case (a): Cold cache + deferred non-priority app finishes BEFORE dumpsys promotes system app
  let resolveDumpsysA;
  await ui.reloadWithKsu(
    {
      exec(cmd, _opts, cbName) {
        if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
          ui.ctx[cbName](
            0,
            [
              "__FOUND__:/data/adb/impad_ultra_scope.conf",
              "# I'm Pad Ultra Zygisk scope",
              "__SCOPE_END__",
              "__USERMETA__:0:主空间",
              "__USER__:0",
              "package:com.tencent.mm",
              "package:com.other.deferred",
              "__SYS__",
              "package:com.corp.syswecom",
            ].join("\n"),
            ""
          );
        } else if (cmd.includes("dumpsys package r")) {
          resolveDumpsysA = () => ui.ctx[cbName](0, "__SIG__:wework:com.corp.syswecom\n", "");
        } else {
          ui.ctx[cbName](0, "", "");
        }
      },
      getPackagesInfo(rawPkgs) {
        const pkgs = JSON.parse(rawPkgs);
        const labels = {
          "com.tencent.mm": "微信",
          "com.other.deferred": "延迟第三方",
          "com.corp.syswecom": "系统企微",
        };
        return JSON.stringify(pkgs.map((p) => ({ packageName: p, appLabel: labels[p] || p })));
      },
    },
    { waitEnrich: false }
  );

  // Let queryPackageLabelsAsync chunk finish and stamp cacheState.ts = Date.now()
  await new Promise((r) => setTimeout(r, 15));
  resolveDumpsysA();
  await ui.evalExpr("bgEnrichPromise");

  const persistedA = JSON.parse(store.get("impad_pkg_labels_v1"));
  assert.ok(persistedA.ts > 0, "later system-app promotion must not clobber valid cache ts back to 0");
  assert.equal(persistedA.labels["com.other.deferred"], "延迟第三方");
  assert.equal(persistedA.labels["com.corp.syswecom"], "系统企微");

  // Sub-case (b): Cold cache + no deferred apps (all priority) + later dumpsys promotion
  store.clear();
  let resolveDumpsysB;
  await ui.reloadWithKsu(
    {
      exec(cmd, _opts, cbName) {
        if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
          ui.ctx[cbName](
            0,
            [
              "__FOUND__:/data/adb/impad_ultra_scope.conf",
              "# I'm Pad Ultra Zygisk scope",
              "__SCOPE_END__",
              "__USERMETA__:0:主空间",
              "__USER__:0",
              "package:com.tencent.mm",
              "__SYS__",
              "package:com.corp.syswecom2",
            ].join("\n"),
            ""
          );
        } else if (cmd.includes("dumpsys package r")) {
          resolveDumpsysB = () => ui.ctx[cbName](0, "__SIG__:wework:com.corp.syswecom2\n", "");
        } else {
          ui.ctx[cbName](0, "", "");
        }
      },
      getPackagesInfo(rawPkgs) {
        const pkgs = JSON.parse(rawPkgs);
        const labels = {
          "com.tencent.mm": "微信",
          "com.corp.syswecom2": "系统企微二",
        };
        return JSON.stringify(pkgs.map((p) => ({ packageName: p, appLabel: labels[p] || p })));
      },
    },
    { waitEnrich: false }
  );

  resolveDumpsysB();
  await ui.evalExpr("bgEnrichPromise");

  const persistedB = JSON.parse(store.get("impad_pkg_labels_v1"));
  assert.ok(persistedB.ts > 0, "Phase 1 cache ts must survive later Phase 2 promotion when no deferred apps exist");
  assert.equal(persistedB.labels["com.tencent.mm"], "微信");
  assert.equal(persistedB.labels["com.corp.syswecom2"], "系统企微二");
});
