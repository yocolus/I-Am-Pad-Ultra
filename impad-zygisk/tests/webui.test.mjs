import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import zlib from "node:zlib";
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
    "btn-retry",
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
          configReadError,
          savedWildcardPkgs: [...savedWildcardRules.keys()],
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
  assert.equal(ui.ctx.usesDexKitCache("com.zwfw.YueZhengYi", ""), true);
  assert.equal(ui.ctx.usesDexKitCache("com.tencent.weworklocal", ""), true);
  assert.equal(ui.ctx.usesDexKitCache("com.tencent.mobileqq", ""), false);
  assert.equal(ui.ctx.usesDexKitCache("com.tencent.tim", ""), false);
  assert.equal(ui.ctx.usesDexKitCache("com.xunmeng.pinduoduo", ""), false);
  assert.equal(ui.ctx.usesDexKitCache("com.tencent.wework", ""), false);
  assert.equal(ui.ctx.usesDexKitCache("com.xingin.xhs", ""), false);
  assert.equal(ui.ctx.usesDexKitCache("com.custom.app", "qq"), false);
  assert.equal(ui.ctx.usesDexKitCache("com.custom.app", "pdd"), false);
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
            "__USERS_OK__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.tencent.mm",
            "package:com.tencent.mobileqq",
            "package:com.alibaba.android.rimet",
            "__USER_3_OK__:0",
            "__SYS__",
            "__USER_S_OK__:0",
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
            "__USERS_OK__",
            "__USERMETA__:0:主空间",
            "__USERMETA__:999:分身",
            "__USER__:0",
            "package:com.tencent.mm",
            "__USER_3_OK__:0",
            "__SYS__",
            "__USER_S_OK__:0",
            "__USER__:999",
            "package:com.tencent.mm",
            "__USER_3_OK__:999",
            "__SYS__",
            "__USER_S_OK__:999",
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

test("half-failed per-user scan (-3 failed while -s succeeded, and vice versa) never auto-prunes valid apps", async () => {
  const ui = await createWebUiSandbox();

  // Case 1: -3 failed (__USER_3_ERR__:0), -s succeeded (__USER_S_OK__:0)
  const pruneCmds1 = [];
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
            "__USERS_OK__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "__USER_3_ERR__:0",
            "__SYS__",
            "package:com.tencent.mobileqq",
            "__USER_S_OK__:0",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("PRUNED_OK")) {
        pruneCmds1.push(cmd);
        ui.ctx[cbName](0, "PRUNED_OK\n", "");
      } else {
        ui.ctx[cbName](0, "", "");
      }
    },
    getPackagesInfo() {
      return JSON.stringify([{ packageName: "com.tencent.mobileqq", appLabel: "QQ" }]);
    },
  });

  const st1 = ui.getState();
  assert.deepEqual(st1.enumeratedUsers, []);
  assert.equal(st1.allUsersEnumerated, false);
  assert.ok(st1.selectedSet.includes("com.tencent.mm@0"), "third-party WeChat must not be pruned when -3 failed");
  assert.ok(st1.selectedSet.includes("com.tencent.mobileqq@0"));
  assert.equal(pruneCmds1.length, 0, "must issue zero auto-prune writes on half-failed scan");

  // Case 2: -3 succeeded (__USER_3_OK__:0), -s failed (__USER_S_ERR__:0)
  const pruneCmds2 = [];
  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "com.tencent.mm@0",
            "com.corp.sysapp@0",
            "__SCOPE_END__",
            "__USERS_OK__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.tencent.mm",
            "__USER_3_OK__:0",
            "__SYS__",
            "__USER_S_ERR__:0",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("PRUNED_OK")) {
        pruneCmds2.push(cmd);
        ui.ctx[cbName](0, "PRUNED_OK\n", "");
      } else {
        ui.ctx[cbName](0, "", "");
      }
    },
    getPackagesInfo() {
      return JSON.stringify([{ packageName: "com.tencent.mm", appLabel: "微信" }]);
    },
  });

  const st2 = ui.getState();
  assert.deepEqual(st2.enumeratedUsers, []);
  assert.ok(st2.selectedSet.includes("com.corp.sysapp@0"), "system app must not be pruned when -s failed");
  assert.equal(pruneCmds2.length, 0, "must issue zero auto-prune writes when -s failed");
});

test("config read failure disables save and blocks overwrite even when listPackages works, then recovers on retry", async () => {
  const ui = await createWebUiSandbox();
  const writeCmds = [];
  let failRead = true;

  const mockKsu = {
    exec(cmd, _opts, cbName) {
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        if (failRead) {
          ui.ctx[cbName](
            0,
            [
              "__READ_ERR__:/data/adb/modules/impad_ultra_zygisk/scope.conf",
              "__SCOPE_END__",
              "__USERS_OK__",
              "__USERMETA__:0:主空间",
              "__USER__:0",
              "package:com.tencent.mm",
              "package:com.tencent.mobileqq",
              "__USER_3_OK__:0",
              "__SYS__",
              "__USER_S_OK__:0",
            ].join("\n"),
            ""
          );
        } else {
          ui.ctx[cbName](
            0,
            [
              "__FOUND__:/data/adb/modules/impad_ultra_zygisk/scope.conf",
              "# I'm Pad Ultra Zygisk scope",
              "com.tencent.mm@0",
              "__SCOPE_END__",
              "__USERS_OK__",
              "__USERMETA__:0:主空间",
              "__USER__:0",
              "package:com.tencent.mm",
              "package:com.tencent.mobileqq",
              "__USER_3_OK__:0",
              "__SYS__",
              "__USER_S_OK__:0",
            ].join("\n"),
            ""
          );
        }
      } else if (cmd.includes("TMP_PERSIST") || cmd.includes("PRUNED_OK")) {
        writeCmds.push(cmd);
        ui.ctx[cbName](0, "OK:1\n", "");
      } else {
        ui.ctx[cbName](0, "", "");
      }
    },
    listPackages(kind) {
      return kind === "user" ? JSON.stringify(["com.tencent.mm", "com.tencent.mobileqq"]) : "[]";
    },
    getPackagesInfo() {
      return JSON.stringify([
        { packageName: "com.tencent.mm", appLabel: "微信" },
        { packageName: "com.tencent.mobileqq", appLabel: "QQ" },
      ]);
    },
  };

  await ui.reloadWithKsu(mockKsu);
  assert.equal(ui.getState().configReadError, true);
  assert.equal(ui.elements.get("btn-save").disabled, true);
  assert.equal(ui.elements.get("btn-retry").classList.contains("show"), true);

  // Attempting to save during read error must issue zero writes
  await ui.ctx.saveConfig();
  assert.equal(writeCmds.length, 0, "saveConfig must not write anything when configReadError is true");

  // Also verify ksuExec errno != 0 blocks save even if listPackages returns apps
  await ui.reloadWithKsu({
    ...mockKsu,
    exec(cmd, _opts, cbName) {
      if (cmd.includes("TMP_PERSIST")) {
        writeCmds.push(cmd);
      }
      ui.ctx[cbName](1, "", "permission denied");
    },
  });
  assert.equal(ui.getState().configReadError, true);
  assert.equal(ui.elements.get("btn-save").disabled, true);
  await ui.ctx.saveConfig();
  assert.equal(writeCmds.length, 0, "saveConfig must not write after ksuExec errno != 0");

  // Retry succeeds -> save re-enabled with real config
  failRead = false;
  await ui.reloadWithKsu(mockKsu);
  assert.equal(ui.getState().configReadError, false);
  assert.equal(ui.elements.get("btn-save").disabled, false);
  assert.equal(ui.elements.get("btn-retry").classList.contains("show"), false);
  assert.deepEqual(ui.getState().selectedSet, ["com.tencent.mm@0"]);
});

test("normal save preserves @all wildcard when only diag_log changes, and narrows when a space is unchecked", async () => {
  const ui = await createWebUiSandbox();
  const savedCmds = [];

  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "com.tencent.mm@all",
            "com.tencent.mobileqq",
            "__SCOPE_END__",
            "__USERS_OK__",
            "__USERMETA__:0:主空间",
            "__USERMETA__:999:分身",
            "__USER__:0",
            "package:com.tencent.mm",
            "package:com.tencent.mobileqq",
            "__USER_3_OK__:0",
            "__SYS__",
            "__USER_S_OK__:0",
            "__USER__:999",
            "package:com.tencent.mobileqq",
            "__USER_3_OK__:999",
            "__SYS__",
            "__USER_S_OK__:999",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes('printf "OK:%d')) {
        savedCmds.push(cmd);
        ui.ctx[cbName](
          0,
          "__SAVE_RESULT__:persist=1:active=1:update=0:written=1:stop_ok=1:stop_fail=0\nOK:1\n",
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
      ]);
    },
  });

  // Toggle diag_log only -> save must preserve @all for both WeChat and QQ
  ui.ctx.toggleDiagLog();
  await ui.ctx.saveConfig();
  assert.equal(savedCmds.length, 1);
  assert.ok(savedCmds[0].includes("'com.tencent.mm@all'"), "WeChat @all must be preserved when only diag_log changes");
  assert.ok(!savedCmds[0].includes("'com.tencent.mm@0'"), "must not downgrade WeChat @all to @0");
  assert.ok(savedCmds[0].includes("'com.tencent.mobileqq@all'"), "bare QQ wildcard must be preserved as @all");
  assert.ok(savedCmds[0].includes("safe_code_cache_dir"), "save cleanup must guard against symlink traversal");

  // Now uncheck QQ User 999 -> QQ must narrow to com.tencent.mobileqq@0 while WeChat stays @all
  ui.evalExpr(`selectedSet.delete("com.tencent.mobileqq@999");`);
  await ui.ctx.saveConfig();
  assert.equal(savedCmds.length, 2);
  assert.ok(savedCmds[1].includes("'com.tencent.mm@all'"), "untouched WeChat @all stays wildcard");
  assert.ok(savedCmds[1].includes("'com.tencent.mobileqq@0'"), "narrowed QQ must serialize concrete @0");
  assert.ok(!savedCmds[1].includes("'com.tencent.mobileqq@all'"), "narrowed QQ must drop @all");
});

test("toggling diag_log while saveConfig is in-flight keeps unsaved state and rejects OK:0 or warns on force-stop failures", async () => {
  const ui = await createWebUiSandbox();
  let resolveSave;
  let saveScript = "";
  let nextSaveOutput = "";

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
            "__USERS_OK__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.tencent.mm",
            "__USER_3_OK__:0",
            "__SYS__",
            "__USER_S_OK__:0",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes('printf "OK:%d')) {
        saveScript = cmd;
        resolveSave = () => ui.ctx[cbName](0, nextSaveOutput, "");
      } else {
        ui.ctx[cbName](0, "", "");
      }
    },
    getPackagesInfo() {
      return JSON.stringify([{ packageName: "com.tencent.mm", appLabel: "微信" }]);
    },
  });

  // 1) OK:0 must NOT be treated as saved
  ui.ctx.toggleDiagLog(); // false -> true
  nextSaveOutput = "__SAVE_RESULT__:persist=1:active=0:update=0:written=0:stop_ok=0:stop_fail=0\nOK:0\n";
  const saveZeroPromise = ui.ctx.saveConfig();
  await new Promise((r) => setTimeout(r, 25));
  resolveSave();
  await saveZeroPromise;
  assert.equal(ui.getState().savedDiagLogEnabled, false, "OK:0 must not update savedDiagLogEnabled");
  assert.equal(ui.ctx.isDirty(), true, "OK:0 must leave changes dirty");
  assert.ok(ui.elements.get("banner").textContent.includes("未生效"));

  // 2) Toggling diag_log while save is in-flight: submitted=true, toggled to false mid-flight -> remains dirty!
  nextSaveOutput = "__SAVE_RESULT__:persist=1:active=1:update=0:written=1:stop_ok=0:stop_fail=1\nOK:1\n";
  const saveMidPromise = ui.ctx.saveConfig();
  await new Promise((r) => setTimeout(r, 25));
  assert.ok(saveScript.includes("# @diag_log=1"), "submitted script must reflect snapshot before mid-flight toggle");
  ui.ctx.toggleDiagLog(); // toggled back to false while save is still awaiting exec
  resolveSave();
  await saveMidPromise;

  const afterMid = ui.getState();
  assert.equal(afterMid.savedDiagLogEnabled, true, "savedDiagLogEnabled must use submitted snapshot (true)");
  assert.equal(afterMid.diagLogEnabled, false, "current UI diagLogEnabled remains toggled (false)");
  assert.equal(ui.ctx.isDirty(), true, "mid-flight toggle must remain dirty so user sees unsaved edit");
  assert.ok(ui.elements.get("banner").textContent.includes("强停失败 1"), "force-stop failure must be surfaced");
});

test("diagnostics shell script guards against symlink traversal and caps file reads", async () => {
  const ui = await createWebUiSandbox();
  let diagCmd = "";

  await ui.reloadWithKsu({
    exec(cmd, _opts, cbName) {
      if (cmd.includes("=== I'm Pad Ultra Diagnostics ===")) {
        diagCmd = cmd;
        ui.ctx[cbName](0, "=== I'm Pad Ultra Diagnostics ===\n", "");
      } else if (cmd.includes("__FOUND__") && cmd.includes("__USER__")) {
        ui.ctx[cbName](
          0,
          [
            "__FOUND__:/data/adb/impad_ultra_scope.conf",
            "# I'm Pad Ultra Zygisk scope",
            "com.tencent.mm@0",
            "__SCOPE_END__",
            "__USERS_OK__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.tencent.mm",
            "__USER_3_OK__:0",
            "__SYS__",
            "__USER_S_OK__:0",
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

  await ui.ctx.copyDiagnostics();
  assert.ok(diagCmd.includes('[ -L "$UDIR" ] || [ -L "$BASE" ] || [ -L "$CDIR" ] || [ -L "$META" ]'));
  assert.ok(diagCmd.includes('head -c 8192 "$META"'));
  assert.ok(diagCmd.includes('tail -c 65536 "$DLOG"'));
  assert.ok(diagCmd.includes('head -c 65536 "$CONF"'));
});

function parseZipArchiveForTest(zipBytes) {
  const buf = Buffer.from(zipBytes);
  // Locate EOCD
  const eocdOff = buf.length - 22;
  assert.equal(buf.readUInt32LE(eocdOff), 0x06054b50, "EOCD signature must match");
  const entryCount = buf.readUInt16LE(eocdOff + 10);
  const cdSize = buf.readUInt32LE(eocdOff + 12);
  const cdOffset = buf.readUInt32LE(eocdOff + 16);
  assert.equal(cdOffset + cdSize, eocdOff, "central directory must end right before EOCD");

  const files = new Map();
  let cdPos = cdOffset;
  for (let i = 0; i < entryCount; i++) {
    assert.equal(buf.readUInt32LE(cdPos), 0x02014b50, "CD header signature must match");
    const method = buf.readUInt16LE(cdPos + 10);
    const crc = buf.readUInt32LE(cdPos + 16);
    const compSize = buf.readUInt32LE(cdPos + 20);
    const uncompSize = buf.readUInt32LE(cdPos + 24);
    const nameLen = buf.readUInt16LE(cdPos + 28);
    const extraLen = buf.readUInt16LE(cdPos + 30);
    const commentLen = buf.readUInt16LE(cdPos + 32);
    const localOff = buf.readUInt32LE(cdPos + 42);
    const name = buf.subarray(cdPos + 46, cdPos + 46 + nameLen).toString("utf8");
    cdPos += 46 + nameLen + extraLen + commentLen;

    assert.equal(buf.readUInt32LE(localOff), 0x04034b50, "Local header signature must match");
    const localNameLen = buf.readUInt16LE(localOff + 26);
    const localExtraLen = buf.readUInt16LE(localOff + 28);
    const dataStart = localOff + 30 + localNameLen + localExtraLen;
    const compBytes = buf.subarray(dataStart, dataStart + compSize);
    const raw = method === 8 ? zlib.inflateRawSync(compBytes) : compBytes;
    assert.equal(raw.length, uncompSize, `uncompressed size mismatch for ${name}`);
    files.set(name, { method, crc, raw: raw.toString("utf8") });
  }
  return files;
}

test("diag button automatically switches between 复制诊断信息 and 下载诊断日志 when diag_log toggles", async () => {
  const ui = await createWebUiSandbox();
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
            "__USERS_OK__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.tencent.mm",
            "__USER_3_OK__:0",
            "__SYS__",
            "__USER_S_OK__:0",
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

  assert.equal(ui.elements.get("btn-diag-log").textContent, "详细日志: 关");
  assert.equal(ui.elements.get("btn-diag").textContent, "复制诊断信息");

  ui.ctx.toggleDiagLog();
  assert.equal(ui.elements.get("btn-diag-log").textContent, "详细日志: 开");
  assert.equal(ui.elements.get("btn-diag").textContent, "下载诊断日志");

  ui.ctx.toggleDiagLog();
  assert.equal(ui.elements.get("btn-diag-log").textContent, "详细日志: 关");
  assert.equal(ui.elements.get("btn-diag").textContent, "复制诊断信息");
});

test("buildZipBytes produces valid ZIP archives with both Store and Deflate-raw compression", async () => {
  const repeated = "I/ImpPad: Zygisk: hooked target=0x12345678 bridge=0x87654321\n".repeat(40);
  const sampleEntries = [
    { name: "01_summary.txt", content: "module: 1.6.5-pre.2\n中文路径测试\n" },
    { name: "02_startup_logs/com.tencent.mm_u0.log", content: repeated },
    { name: "../evil/../03_module_logcat.txt", content: "safe\n" },
  ];

  // 1) Store fallback (no CompressionStream)
  const uiStore = await createWebUiSandbox(null, { TextEncoder });
  const storeZip = await uiStore.ctx.buildZipBytes(sampleEntries, new Date("2026-12-27T01:05:06"));
  const storeFiles = parseZipArchiveForTest(storeZip);
  assert.equal(storeFiles.size, 3);
  assert.equal(storeFiles.get("01_summary.txt").method, 0);
  assert.equal(storeFiles.get("01_summary.txt").raw, "module: 1.6.5-pre.2\n中文路径测试\n");
  assert.equal(storeFiles.get("02_startup_logs/com.tencent.mm_u0.log").method, 0);
  assert.equal(storeFiles.get("02_startup_logs/com.tencent.mm_u0.log").raw, repeated);
  assert.ok(storeFiles.has("evil/03_module_logcat.txt"), "path traversal segments must be stripped");

  // 2) Deflate-raw path (with CompressionStream)
  if (typeof globalThis.CompressionStream === "function") {
    const uiDeflate = await createWebUiSandbox(null, {
      TextEncoder,
      CompressionStream: globalThis.CompressionStream,
    });
    const deflateZip = await uiDeflate.ctx.buildZipBytes(sampleEntries, new Date("2026-12-27T01:05:06"));
    assert.ok(deflateZip.length < storeZip.length, "deflate-raw should compress repetitive logs");
    const deflateFiles = parseZipArchiveForTest(deflateZip);
    assert.equal(deflateFiles.get("02_startup_logs/com.tencent.mm_u0.log").method, 8);
    assert.equal(deflateFiles.get("02_startup_logs/com.tencent.mm_u0.log").raw, repeated);
    assert.equal(deflateFiles.get("01_summary.txt").raw, "module: 1.6.5-pre.2\n中文路径测试\n");
  }
});

test("handleDiagnosticsAction exports structured ZIP to Download when diag_log is enabled and supports multi-chunk base64", async () => {
  const ui = await createWebUiSandbox(null, { TextEncoder });
  let collectCmd = "";
  const writeCmds = [];
  let assembledChunks = [];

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
            "__SCOPE_END__",
            "__USERS_OK__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.tencent.mm",
            "__USER_3_OK__:0",
            "__SYS__",
            "__USER_S_OK__:0",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("Diagnostics (Detailed ZIP)")) {
        collectCmd = cmd;
        const tokMatch = cmd.match(/TOK="([A-Za-z0-9]+)"/);
        const tok = tokMatch[1];
        // Generate > 45 KB of data so Store-mode base64 exceeds 45600 chars (2+ chunks).
        const bigLog = Array.from({ length: 1800 }, (_, i) =>
          `line-${i.toString(16).padStart(4, "0")}-${((i * 2654435761) >>> 0).toString(16).padStart(8, "0")}-startup`
        ).join("\n");
        ui.ctx[cbName](
          0,
          [
            `__IMPAD_FILE__:${tok}:01_summary.txt`,
            "=== I'm Pad Ultra Diagnostics (Detailed ZIP) ===",
            "user 0 (flags=4c13) running",
            `__IMPAD_FILE__:${tok}:02_startup_logs/com.tencent.mm_u0.log`,
            bigLog,
            `__IMPAD_FILE__:${tok}:03_module_logcat.txt`,
            "12-27 01:00:00.000 I/ImpPad: test",
            `__IMPAD_FILE__:${tok}:04_crash_and_events.txt`,
            "(none)",
            `__IMPAD_FILE__:${tok}:05_cache_and_tinker.txt`,
            "cache_meta: missing",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("EOF_IMPAD_B64")) {
        writeCmds.push(cmd);
        const m = cmd.match(/EOF_IMPAD_B64'[^\n]*\n([\s\S]*?)\nEOF_IMPAD_B64/);
        assert.ok(m, "write command must carry base64 heredoc");
        assembledChunks.push(Buffer.from(m[1].replace(/\s+/g, ""), "base64"));
        const isLast = cmd.includes("__ZIP_SAVED__");
        if (isLast) {
          const totalLen = assembledChunks.reduce((acc, b) => acc + b.length, 0);
          const nameMatch = cmd.match(/OUT="\$DL_DIR\/([^"]+)"/);
          ui.ctx[cbName](0, `__ZIP_SAVED__:Download/${nameMatch[1]}:${totalLen}\n`, "");
        } else {
          ui.ctx[cbName](0, "__ZIP_CHUNK_OK__:0\n", "");
        }
      } else {
        ui.ctx[cbName](0, "", "");
      }
    },
    getPackagesInfo() {
      return JSON.stringify([{ packageName: "com.tencent.mm", appLabel: "微信" }]);
    },
  });

  assert.equal(ui.elements.get("btn-diag").textContent, "下载诊断日志");
  await ui.ctx.handleDiagnosticsAction();

  // Verify collection script security, privacy hygiene, and enriched diagnostic fields
  assert.ok(collectCmd.includes("users (sanitized)"), "users list must redact nicknames");
  assert.ok(collectCmd.includes("module_state: active="), "must report module active/pending_update state");
  assert.ok(collectCmd.includes("page_size="), "must report kernel page size for 16 KiB diagnostics");
  assert.ok(collectCmd.includes("pad_props: chars="), "must capture OEM tablet/foldable properties");
  assert.ok(collectCmd.includes("primaryCpuAbi="), "must capture target app version and ABI");
  assert.ok(collectCmd.includes("KICK_TO_LOGIN|ACCOUNT_KICKED"), "must capture kick events for scoped apps");
  assert.ok(collectCmd.includes("impad|dexkit|tinker_class|rfix"), "must strictly filter /proc/pid/maps");
  assert.ok(collectCmd.includes('[ -L "$UDIR" ] || [ -L "$BASE" ] || [ -L "$CDIR" ] || [ -L "$DLOG" ]'));
  assert.ok(collectCmd.includes('tail -c "$CAP" "$DLOG"'));
  assert.ok(collectCmd.includes('head -c 16384 "$META"'));
  assert.ok(collectCmd.includes("CRASH_PIDS="), "crash buffer must scope by matching PIDs");

  // Verify chunked write stayed well under Linux MAX_ARG_STRLEN (128 KiB) and produced a valid ZIP
  assert.ok(writeCmds.length >= 2, `expected multi-chunk write, got ${writeCmds.length}`);
  for (const wcmd of writeCmds) {
    assert.ok(wcmd.length < 64 * 1024, "every chunk command must stay well below 128 KiB MAX_ARG_STRLEN");
    assert.ok(wcmd.includes('[ ! -L "/data/media/0/Download" ]'), "must guard Download dir against symlinks");
  }
  const reconstructed = Buffer.concat(assembledChunks);
  const unpacked = parseZipArchiveForTest(reconstructed);
  assert.equal(unpacked.size, 5);
  assert.ok(unpacked.has("01_summary.txt"));
  assert.ok(unpacked.has("02_startup_logs/com.tencent.mm_u0.log"));
  assert.ok(unpacked.has("03_module_logcat.txt"));
  assert.ok(unpacked.has("04_crash_and_events.txt"));
  assert.ok(unpacked.has("05_cache_and_tinker.txt"));
  assert.ok(ui.elements.get("banner").textContent.includes("诊断日志已导出至 Download/impad_ultra_diag_"));
  assert.equal(ui.elements.get("btn-diag").textContent, "下载诊断日志");
});

test("downloadDiagnosticsZip falls back to clipboard summary and cleans up temp file on save failure", async () => {
  let clipboardText = "";
  const ui = await createWebUiSandbox(null, {
    TextEncoder,
    navigator: {
      clipboard: {
        writeText: async (text) => {
          clipboardText = text;
        },
      },
    },
  });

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
            "__SCOPE_END__",
            "__USERS_OK__",
            "__USERMETA__:0:主空间",
            "__USER__:0",
            "package:com.tencent.mm",
            "__USER_3_OK__:0",
            "__SYS__",
            "__USER_S_OK__:0",
          ].join("\n"),
          ""
        );
      } else if (cmd.includes("Diagnostics (Detailed ZIP)")) {
        const tok = cmd.match(/TOK="([A-Za-z0-9]+)"/)[1];
        ui.ctx[cbName](
          0,
          `__IMPAD_FILE__:${tok}:01_summary.txt\n=== Summary Fallback ===\n`,
          ""
        );
      } else if (cmd.includes("EOF_IMPAD_B64")) {
        ui.ctx[cbName](2, "", "Download directory unavailable");
      } else {
        ui.ctx[cbName](0, "", "");
      }
    },
    getPackagesInfo() {
      return JSON.stringify([{ packageName: "com.tencent.mm", appLabel: "微信" }]);
    },
  });

  await ui.ctx.handleDiagnosticsAction();
  assert.ok(clipboardText.includes("=== Summary Fallback ==="), "must copy summary fallback when ZIP save fails");
  assert.ok(ui.elements.get("banner").textContent.includes("ZIP 导出失败"));
  assert.equal(ui.elements.get("btn-diag").textContent, "下载诊断日志");
});
