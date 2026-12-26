/*
 * 各种「思考 + 工具」组合下，思考框必须留在原地可见。
 *
 * 背景：原来 collapseTurn 取「第一个 step 到最后一个 step」，而 think-box 也是
 * step，于是整轮结束把推理一起搬进默认收起的「操作过程」。这是「深度思考结束后
 * 过程没了」的第二层原因（第一层是 app.js 里 _progToggle 让「结束就收起」生效）。
 */
const fs = require("fs");
const { JSDOM } = require("jsdom");

const ui = fs.readFileSync(process.argv[2], "utf8");

let passed = 0, failed = 0;
function ok(name, cond, extra) {
  if (cond) { passed++; console.log("  \u2705 " + name); }
  else { failed++; console.log("  \u274c " + name + (extra ? "\n       -> " + extra : "")); }
}

const th = (t) => `<details class="step think-box" open><summary><span class="step-label">思考</span></summary><div class="think-body step-body">${t}</div></details>`;
const st = (l) => `<details class="step tool-box"><summary><span class="step-label">${l}</span></summary><div class="tool-body step-body"></div></details>`;
const T = (t) => ({ type: "think", content: t, ms: 4200 });
const K = (n) => ({ type: "tool", tool: n, input: {}, output: "ok", ms: 300 });

function mount(html, segs, busy) {
  const dom = new JSDOM(
    `<!doctype html><html><body><div id="msgList">${html}</div>` +
    `<button id="stopBtn" class="hidden"></button></body></html>`,
    { pretendToBeVisual: true, runScripts: "outside-only" },
  );
  const w = dom.window;
  w.eval("function renderMarkdown(t){return String(t);}");
  w.document.querySelector(".msg.assistant")._segs = segs;
  if (busy) w.document.getElementById("stopBtn").classList.remove("hidden");
  w.eval(ui);
  w.document.dispatchEvent(new w.Event("DOMContentLoaded"));
  return w.document;
}

function run(name, segs, html, expectLogs) {
  const d = mount(`<div class="msg assistant"><div class="body timeline">${html}</div></div>`, segs, false);
  const logs = d.querySelectorAll(".turn-log").length;
  const buried = d.querySelectorAll(".turn-log .think-box").length;
  const visible = d.querySelectorAll(".body > .think-box").length;
  console.log(`  ${name}: 操作过程行=${logs} 思考被折=${buried} 外面可见的思考框=${visible}`);
  ok(`${name} —— 思考不被折走`, buried === 0);
  ok(`${name} —— 思考框仍在 .body 下`, visible >= 1);
  if (expectLogs !== undefined) ok(`${name} —— 操作过程行数=${expectLogs}`, logs === expectLogs);
}

console.log("A: 思考块永远留在原地");
run("思考+2工具", [T("想"), K("look"), K("tap")], th("想") + st("look") + st("tap"), 1);
run("工具+思考+工具", [K("look"), T("再想"), K("tap")], st("look") + th("再想") + st("tap"), 0);
run("思考+4工具", [T("想"), K("a"), K("b"), K("c"), K("d")], th("想") + st("a") + st("b") + st("c") + st("d"), 1);
run("思考+1工具", [T("想"), K("a")], th("想") + st("a"), 0);

console.log("B: 工具调用照常折叠");
{
  const d = mount(
    `<div class="msg assistant"><div class="body timeline">${st("a") + st("b") + st("c")}</div></div>`,
    [K("a"), K("b"), K("c")], false);
  const log = d.querySelector(".turn-log");
  ok("3 个连续工具调用折成一行", !!log);
  ok("行内 3 步", log && log.querySelectorAll(".step").length === 3);
  ok("默认收起", log && !log.hasAttribute("open"));
  ok("标签是「操作过程」", log && /操作过程/.test(log.textContent));
}

console.log("C: 思考之间的工具调用各自成组");
{
  const d = mount(
    `<div class="msg assistant"><div class="body timeline">${th("一") + st("a") + st("b") + th("二") + st("c") + st("d")}</div></div>`,
    [T("一"), K("a"), K("b"), T("二"), K("c"), K("d")], false);
  const logs = d.querySelectorAll(".turn-log");
  ok("两组工具 → 两个操作过程行", logs.length === 2, "got " + logs.length);
  ok("两个思考框都在外面", d.querySelectorAll(".body > .think-box").length === 2);
}

console.log("D: 运行中的每 N 步折叠也不吃思考块");
{
  // 思考 + 6 个工具：旧的 isStep 会把思考也算成一步，折进「5 步」那一行
  const segs = [T("想")];
  let html = th("想");
  ["a", "b", "c", "d", "e", "f"].forEach(function (n) { segs.push(K(n)); html += st(n); });
  const d = mount(`<div class="msg assistant"><div class="body timeline">${html}</div></div>`, segs, /* busy */ true);
  const inFold = d.querySelectorAll(".fold .think-box").length;
  console.log(`     .fold 行数=${d.querySelectorAll(".fold").length} 思考被折=${inFold}`);
  ok("思考块没被折进每 N 步的行里", inFold === 0);
  ok("思考块仍在 .body 下", d.querySelectorAll(".body > .think-box").length === 1);
}

console.log("");
console.log(`  ${passed} passed, ${failed} failed`);
process.exit(failed ? 1 : 0);
