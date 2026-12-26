/*
 * 「思考与操作过程 / 工具调用」的默认展开开关 —— 回归测试。
 *
 * 以前：思考块在 app.js 里写死 `d.open = !s.ms`，完全不看配置；工具块写死
 * `d.open = false`。所以设置里把开关切成「折叠」，思考过程照样展开
 * （用户报的「默认展开关不掉」）。
 *
 * 这个测试直接装载真实的 index.html + app.js（不是只测 android-ui.js），
 * 因为 open 状态是 app.js 的 segEl() 决定的。
 */
const fs = require("fs");
const path = require("path");
const { JSDOM } = require("jsdom");

const root = process.argv[2] || "app";
const indexPath = process.argv[3] || "/tmp/ls/index.html";

const html = fs.readFileSync(indexPath, "utf8");
const app = fs.readFileSync(path.join(root, "web-src/app.js"), "utf8");

let passed = 0, failed = 0;
function ok(name, cond, extra) {
  if (cond) { passed++; console.log("  \u2705 " + name); }
  else { failed++; console.log("  \u274c " + name + (extra ? "\n       -> " + extra : "")); }
}

let w;
try {
  const dom = new JSDOM(html, {
    pretendToBeVisual: true,
    runScripts: "outside-only",
    url: "http://127.0.0.1/",
  });
  w = dom.window;
  // 不真的跑定时器、不发网络请求：只装载函数定义
  w.setInterval = () => 0;
  w.setTimeout = () => 0;
  w.fetch = () => new Promise(() => {});
  // app.js 里 `let config` 是全局词法绑定，外部 eval 看不到它。
  // 所以在同一个作用域里再追加一小段，把需要的东西挂到 window 上。
  w.eval(app + `
;window.__setCfg = function (k, v) { config[k] = v; };
window.__segThink = function () { return segEl({ type: "think", content: "想", ms: 0 }).open; };
window.__segTool = function () { return segEl({ type: "tool", tool: "look", input: {}, output: "ok" }).open; };
window.__speech = function (md) { return speechText(addMessage("assistant", md)); };
`);
} catch (e) {
  console.error("装载 app.js 失败:", e.message);
  process.exit(1);
}

function thinkOpen(expand) {
  w.__setCfg("expand_steps", !!expand);
  return w.__segThink();
}
function toolOpen(expand) {
  w.__setCfg("expand_tools", !!expand);
  return w.__segTool();
}

console.log("A: 思考块跟随「思考与操作过程」开关");
ok("开关=折叠 → 思考块收起", thinkOpen(false) === false);
ok("开关=展开 → 思考块展开", thinkOpen(true) === true);

console.log("B: 工具块跟随「工具调用」开关");
ok("开关=折叠 → 工具块收起", toolOpen(false) === false);
ok("开关=展开 → 工具块展开", toolOpen(true) === true);

console.log("C: 朗读文本里不能出现 markdown 记号");
{
  w.__setCfg("expand_steps", false);
  const md = [
    "## 操作步骤", "",
    "先打开**设置**，然后点 `模型管理`。", "",
    "- 第一步：选厂商", "- 第二步：填 Key", "",
    "```js", "const a = 1;", "```", "",
    "| 项目 | 值 |", "|---|---|", "| 窗口 | 1M |", "",
    "> 注意：**别**改错。",
  ].join("\n");
  const out = w.__speech(md);

  console.log("     朗读文本: " + out);
  ok("没有井号（## 标题）", out.indexOf("#") < 0, out);
  ok("没有星号（**加粗**）", out.indexOf("*") < 0, out);
  ok("没有反引号（`代码`）", out.indexOf("`") < 0, out);
  ok("没有代码块内容", out.indexOf("const") < 0, out);
  ok("没有表格竖线", out.indexOf("|") < 0, out);
  ok("没有表格分隔横线", !/-{2,}/.test(out), out);
  ok("正文还在（操作步骤 / 选厂商）",
     out.indexOf("操作步骤") >= 0 && out.indexOf("选厂商") >= 0, out);
}

console.log("");
console.log(`  ${passed} passed, ${failed} failed`);
process.exit(failed ? 1 : 0);
