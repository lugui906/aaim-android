/*
 * 三个手机端交互修复的回归测试：
 *
 *  1. 返回键：先关最上面那一层（菜单 → 弹层 → 抽屉），没东西可关才让原生退出。
 *     原来按返回直接退应用，因为单页应用 `web.canGoBack()` 永远是 false。
 *  2. 侧栏抽屉：顶栏 ☰ 被抽屉盖住（z-index 20 vs 90），只有左滑能关。
 *     现在抽屉里有一条「对话记录 ✕」，遮罩也能点。
 *  3. 执行计划面板：任务跑完后一直占着输入框上方，没有关闭入口。
 *     现在有 ✕，而且关掉之后下一次轮询不会把它拉回来。
 */
const fs = require("fs");
const { JSDOM } = require("jsdom");

const UI = fs.readFileSync(process.argv[2], "utf8");

let passed = 0, failed = 0;
function ok(name, cond, extra) {
  if (cond) { passed++; console.log("  \u2705 " + name); }
  else { failed++; console.log("  \u274c " + name + (extra ? "\n       -> " + extra : "")); }
}
const tick = (ms) => new Promise((r) => setTimeout(r, ms || 40));

function mount(extraBody) {
  const dom = new JSDOM(
    `<!doctype html><html><body>
       <div id="topbar"><button id="moreBtn"></button></div>
       <div id="layout">
         <aside id="sidebar"><button id="newChatBtn">新对话</button></aside>
         <main id="chatArea">
           <div id="msgList"></div>
           <div id="inputBar"><div class="input-card"><textarea id="input"></textarea></div></div>
         </main>
       </div>
       <div class="more-menu hidden" id="moreMenu"><button>菜单项</button></div>
       <div class="modal-mask hidden" id="settingsModal"><div class="modal"><div class="modal-body">设置</div></div></div>
       <div class="modal-back hidden" id="favModal"><div class="modal"><div class="modal-body">收藏</div></div></div>
       ${extraBody || ""}
     </body></html>`,
    { pretendToBeVisual: true, runScripts: "outside-only" },
  );
  const w = dom.window;
  // 手机视口：侧栏才会被当成抽屉（宽屏下它是常驻一栏，返回键不该关它）
  Object.defineProperty(w, "innerWidth", { value: 390, configurable: true });
  Object.defineProperty(w, "innerHeight", { value: 844, configurable: true });
  w.matchMedia = w.matchMedia || function (q) {
    const max = /max-width:\s*(\d+)px/.exec(q);
    const hit = max ? w.innerWidth <= parseInt(max[1], 10) : false;
    return { matches: hit, media: q, addListener() {}, removeListener() {},
             addEventListener() {}, removeEventListener() {} };
  };
  // app.js 的接口：这里只给 android-ui.js 需要的那几个
  w.eval(`
    var config = { sidebar_open: false };
    function updateSidebar() {
      var s = document.getElementById('sidebar');
      s.classList.toggle('hidden', !config.sidebar_open);
    }
    function persistConfig() {}
    function openModal(id) {
      var m = document.getElementById(id);
      if (!m) return;
      m.classList.remove('hidden'); m.classList.add('open');
    }
    function closeModal(id) {
      var m = document.getElementById(id);
      if (!m) return;
      m.classList.remove('open'); m.classList.add('hidden');
    }
  `);
  w.eval(UI);
  w.document.dispatchEvent(new w.Event("DOMContentLoaded"));
  // 真实启动时 app.js 会跑一次 updateSidebar()，这里补上
  w.updateSidebar();
  return { w, d: w.document };
}

async function main() {
  console.log("1: 返回键按「最上层优先」逐层关闭");
  {
    const { w, d } = mount();
    await tick();
    ok("一切关闭时 AaimBack 返回 false（让原生退出）", w.AaimBack() === false);

    // 弹层
    w.openModal("settingsModal");
    await tick();
    ok("打开设置页后原生会知道「有东西可关」",
       w.document.querySelectorAll(".modal-mask.open").length === 1);
    ok("第一次返回关掉设置页", w.AaimBack() === true);
    await tick(60);
    ok("设置页确实关了",
       d.getElementById("settingsModal").classList.contains("hidden"));
    ok("关了之后再按返回 → false", w.AaimBack() === false);

    // 两层弹层：后开的先关
    w.openModal("settingsModal");
    w.openModal("favModal");
    await tick();
    ok("两层都开着时，返回先关最上面那层（收藏）", w.AaimBack() === true);
    await tick(60);
    ok("收藏关了、设置还开着",
       d.getElementById("favModal").classList.contains("hidden") &&
       !d.getElementById("settingsModal").classList.contains("hidden"));
    ok("再按一次返回关掉设置", w.AaimBack() === true);
    await tick(60);
    ok("两层都关了", w.AaimBack() === false);

    // 抽屉
    w.config.sidebar_open = true;
    w.updateSidebar();
    await tick();
    ok("抽屉开着时按返回先关抽屉", w.AaimBack() === true);
    await tick(60);
    ok("抽屉确实关了",
       d.getElementById("sidebar").classList.contains("hidden"));

    // 顶栏下拉菜单优先于其它
    w.openModal("settingsModal");
    d.getElementById("moreMenu").classList.remove("hidden");
    await tick();
    ok("菜单开着时返回先关菜单（它是最临时的一层）", w.AaimBack() === true);
    ok("菜单关了", d.getElementById("moreMenu").classList.contains("hidden"));
    ok("设置页还开着", !d.getElementById("settingsModal").classList.contains("hidden"));
  }

  console.log("2: 抽屉有关闭按钮，遮罩可点");
  {
    const { w, d } = mount();
    await tick();
    const head = d.getElementById("androidSideHead");
    ok("抽屉里插入了「对话记录」条", !!head);
    ok("里面有标题", !!head && /对话记录/.test(head.textContent));
    const btn = d.getElementById("androidSideClose");
    ok("有关闭按钮 ✕", !!btn);

    const scrim = d.getElementById("androidScrim");
    ok("有真实遮罩元素", !!scrim);

    // 打开抽屉 → 遮罩亮起
    w.config.sidebar_open = true;
    w.updateSidebar();
    await tick(60);
    ok("抽屉打开时遮罩生效（.on）", scrim.classList.contains("on"));

    // 点 ✕ 关闭
    btn.dispatchEvent(new w.MouseEvent("click", { bubbles: true }));
    await tick(60);
    ok("点 ✕ 能关闭抽屉", d.getElementById("sidebar").classList.contains("hidden"));
    ok("关掉后遮罩退场", !scrim.classList.contains("on"));

    // 点遮罩关闭
    w.config.sidebar_open = true;
    w.updateSidebar();
    await tick(60);
    scrim.dispatchEvent(new w.MouseEvent("click", { bubbles: true }));
    await tick(60);
    ok("点遮罩也能关闭抽屉", d.getElementById("sidebar").classList.contains("hidden"));

    // 按钮不能把点击冒泡出去（否则会触发抽屉里的其它 handler）
    let bubbled = false;
    d.getElementById("sidebar").addEventListener("click", () => { bubbled = true; });
    w.config.sidebar_open = true;
    w.updateSidebar();
    await tick(60);
    d.getElementById("androidSideClose").dispatchEvent(new w.MouseEvent("click", { bubbles: true }));
    await tick(60);
    ok("✕ 的点击不会冒泡到侧栏", bubbled === false);
  }

  console.log("3: 执行计划面板已按需求移除");
  {
    const plan = { title: "整理照片", done: 2, total: 2,
                   steps: [{ text: "扫描相册", status: "done" },
                           { text: "按日期归档", status: "done" }] };
    const { w, d } = mount();
    w.fetch = function () {
      return Promise.resolve({ json: function () { return Promise.resolve(plan); } });
    };
    await tick(1300);
    ok("不创建计划面板", !d.getElementById("androidPlan"));
    ok("页面仍正常显示输入框", !!d.getElementById("inputBar"));
  }

  console.log("4: 长计划同样不展示");
  {
    const steps = [];
    for (let k = 1; k <= 12; k++) {
      steps.push({ text: "第" + k + "步：长计划", status: "done", note: "" });
    }
    const longPlan = { title: "长计划", done: 12, total: 12, steps };
    const { w, d } = mount();
    w.fetch = function () {
      return Promise.resolve({ json: function () { return Promise.resolve(longPlan); } });
    };
    await tick(1300);
    ok("长计划也不创建面板", !d.getElementById("androidPlan"));
  }

  console.log("");
  console.log(`  ${passed} passed, ${failed} failed`);
  process.exit(failed ? 1 : 0);
}

main().catch((e) => { console.error(e); process.exit(1); });
