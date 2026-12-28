/* TextDiff 前端：无构建 Vue3 应用。
   提交对比 / 作业列表 / 类 Git 三分区结果展示（字符级高亮 + 懒加载）。 */
const { createApp, reactive, ref, computed, onMounted, onBeforeUnmount, watch, nextTick } = Vue;

/* ---------- API ---------- */
/* api/jpost 为统一入口（含锁闭闸）：锁闭期间的配置写请求在前端就地拒绝（不发请求），
   与后端 ConfigWriteGuard 同一套路径表；真正发请求走 _rawApi。 */
async function _rawApi(url, opts) {
  const r = await fetch(url, opts);
  const text = await r.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch (e) { data = text; }
  if (!r.ok) {
    const msg = (data && data.detail) ? data.detail : ("请求失败 " + r.status);
    throw new Error(typeof msg === "string" ? msg : JSON.stringify(msg));
  }
  return data;
}

/* ---------- 配置锁闭（🔒）----------
   后端 423 兜底拦截一切配置写请求；这里在前端提前拦截，提交行为给出明确提示。
   cfgLock.locked 由 /api/config-lock 查询/操作后刷新；设置页整页模糊只读也依赖此状态。 */
const cfgLock = reactive({ locked: false, loaded: false });
const LOCK_WRITE_PREFIXES = [
  "/api/settings/ai", "/api/settings/runtime", "/api/settings/jvm", "/api/settings/extract",
  "/api/settings/tasks", "/api/configs", "/api/config-files", "/api/charset-map",
  "/api/ctis-dyn/import", "/api/discard-fields", "/api/compare-groups", "/api/split-configs",
  "/api/textline-configs", "/api/knowledge", "/api/custom-configs",
];
const LOCK_WRITE_EXEMPT = ["/api/config-lock", "/api/settings/ai/test"];
function lockBlocks(method, url) {
  if (!cfgLock.locked) return false; // 未锁闭一律放行（后台 423 仍兜底）；解锁后写接口立即可用
  const m = (method || "").toUpperCase();
  if (m !== "POST" && m !== "PUT" && m !== "DELETE" && m !== "PATCH") return false;
  const p = url.split("?")[0];
  if (LOCK_WRITE_EXEMPT.some(x => p === x || p.startsWith(x + "/"))) return false;
  return LOCK_WRITE_PREFIXES.some(x => p === x || p.startsWith(x + "/"));
}
async function loadLockState() {
  try {
    const s = await _rawApi("/api/config-lock");
    cfgLock.locked = !!s.locked;
  } catch (e) { /* 查询失败按未锁闭（后端仍兜底） */ }
  cfgLock.loaded = true;
}
async function setLockState(action, key) {
  const r = await _rawApi("/api/config-lock", {
    method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action, key }),
  });
  cfgLock.locked = !!r.locked;
  return r;
}
const LOCK_MSG = "配置已锁闭：本次修改仅驻留当前页面，不会写入任何配置文件；如需修改请先在设置页解除锁闭";
async function api(url, opts) {
  if (lockBlocks((opts && opts.method) || "GET", url)) throw new Error(LOCK_MSG);
  return _rawApi(url, opts);
}
function jpost(url, body) {
  return api(url, {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body),
  });
}

/* ---------- 工具：0-based 列数组 <-> 1-based 序列串 ---------- */
function seqToStr(arr) { return (arr || []).map(i => i + 1).join("/"); }

/* ---------- A/B 横向滚动联动 ----------
   记录明细网格里 A、B 两侧 .cv 各自独立横向滚动（拖一侧另一侧不动）。这里在记录根元素上
   捕获（scroll 事件不冒泡，capture 阶段才能收到子元素滚动）任一格的横向滚动，把另一侧
   全部 .cv 同步到相同 scrollLeft——按字符位对齐（同栏位文本仅小差异，位置语义一致）。
   互斥锁在 rAF 中解除：程序化 scrollLeft 触发的 scroll 事件先于同一帧 rAF 派发，不会回环；
   用户同帧拖另一侧时锁内直接忽略（后写者胜）。表头/表尾块（hscroll）本身单柄整块滚动，
   事件目标是 .rec-body 而非 .cv，天然跳过。
   总开关 scrollSyncOn：查看页头按钮切换（useScrollSyncToggle，localStorage 记忆，默认联动），
   关闭时记录两侧独立滚动。 */
const scrollSyncOn = ref((() => {
  try { return (localStorage.getItem("td_scroll_sync") ?? "1") === "1"; } catch (e) { return true; }
})());
function useScrollSyncToggle() {
  const toggle = () => {
    scrollSyncOn.value = !scrollSyncOn.value;
    try { localStorage.setItem("td_scroll_sync", scrollSyncOn.value ? "1" : "0"); } catch (e) {}
  };
  return { scrollSyncOn, toggle };
}
function useScrollSync() {
  const rootRef = ref(null);
  let lock = false;
  function onScroll(e) {
    if (lock || !scrollSyncOn.value || !rootRef.value) return;
    const t = e.target;
    if (!t || !t.classList || !t.classList.contains("cv")) return;
    const cell = t.closest(".col-a, .col-b");
    if (!cell) return;
    const other = cell.classList.contains("col-a") ? ".col-b" : ".col-a";
    const sl = t.scrollLeft;
    lock = true;
    rootRef.value.querySelectorAll(other + " .cv").forEach(el => {
      if (el.scrollLeft !== sl) el.scrollLeft = sl;
    });
    requestAnimationFrame(() => { lock = false; });
  }
  onMounted(() => {
    if (rootRef.value) rootRef.value.addEventListener("scroll", onScroll, { capture: true, passive: true });
  });
  onBeforeUnmount(() => {
    if (rootRef.value) rootRef.value.removeEventListener("scroll", onScroll, { capture: true });
  });
  return { rootRef };
}

/* ---------- 工具：时间戳(秒) -> 本地时间字符串 ---------- */
function fmtTime(ts) {
  if (!ts) return "—";
  const d = new Date(ts * 1000);
  const p = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

/* ---------- 工具：秒数 -> 耗时可读文本（37秒 / 8分03秒 / 1时05分30秒） ---------- */
function fmtDur(sec) {
  if (sec == null || sec < 0 || !isFinite(sec)) return "—";
  sec = Math.round(sec);
  if (sec < 60) return sec + "秒";
  const m = Math.floor(sec / 60), s = sec % 60;
  if (m < 60) return m + "分" + String(s).padStart(2, "0") + "秒";
  const h = Math.floor(m / 60);
  return h + "时" + String(m % 60).padStart(2, "0") + "分" + String(s).padStart(2, "0") + "秒";
}

/* ---------- 工具：自定义来源名（替代默认 A/B），贯穿结果页/列表/导出 ---------- */
function srcA(cfg) { return (cfg && cfg.source_a) ? cfg.source_a : "A"; }
function srcB(cfg) { return (cfg && cfg.source_b) ? cfg.source_b : "B"; }

/* ---------- 工具：状态评判（与导出 Excel 的 DiffGrade 同规则）----------
   偏离率 = |totalA-totalB| / ((totalA+totalB)/2)；≥50% 严重问题、≥20% 差异明显；
   v0.9.17 验收需求③：只要存在差异记录（含缺失）即「有差异」，无差异才「正常」 */
function gradeOf(s) {
  const ta = (s && s.total_a) || 0, tb = (s && s.total_b) || 0;
  const d = Math.abs(ta - tb), sum = ta + tb;
  const pct = sum ? Math.round(d * 2000 / sum) / 10 : 0; // 相对总和一半的百分比
  const hasDiff = ((s && s.diff) || 0) + ((s && s.only_a) || 0) + ((s && s.only_b) || 0) > 0;
  if (pct >= 50) return { label: "严重问题", cls: "severe", pct, diff: d };
  if (pct >= 20) return { label: "差异明显", cls: "mark", pct, diff: d };
  if (hasDiff) return { label: "有差异", cls: "watch", pct, diff: d };
  return { label: "正常", cls: "ok", pct, diff: d };
}

/* ---------- 全局对话框与通知：应用内统一弹层，替代原生 prompt/confirm/alert ----------
   askConfirm(message, {title, danger}) → Promise<boolean>
   askInput({title, message, value, placeholder}) → Promise<string|null>（取消返回 null）
   notify(message, type='ok') → 顶部 toast，3.5s 自动消失 */
const dialogState = reactive({ open: false, mode: "confirm", title: "", message: "", value: "",
                               placeholder: "", danger: false, okText: "确定", _resolve: null });
const toastState = reactive({ open: false, message: "", type: "ok", _timer: null });

function askConfirm(message, opts) {
  opts = opts || {};
  return new Promise(resolve => {
    Object.assign(dialogState, { open: true, mode: "confirm", title: opts.title || "请确认",
      message, value: "", placeholder: "", danger: !!opts.danger,
      okText: opts.okText || (opts.danger ? "删除" : "确定"), _resolve: resolve });
  });
}
function askInput(opts) {
  return new Promise(resolve => {
    Object.assign(dialogState, { open: true, mode: "input", title: opts.title || "输入",
      message: opts.message || "", value: opts.value || "",
      placeholder: opts.placeholder || "", danger: false, okText: opts.okText || "确定",
      _resolve: resolve });
  });
}
function settleDialog(result) {
  if (!dialogState.open) return;
  dialogState.open = false;
  const r = dialogState._resolve;
  dialogState._resolve = null;
  if (r) r(result);
}
function notify(message, type) {
  toastState.message = message || "";
  toastState.type = type || "ok";
  toastState.open = true;
  if (toastState._timer) clearTimeout(toastState._timer);
  toastState._timer = setTimeout(() => { toastState.open = false; }, 3500);
}

/* 条件组编辑器共用形状：组 = { name, rules: [{cond,key_seq,omit_seq,ignore_seq}] }。
   cond_defs 无 rules（旧后端/旧配置）时回退平铺四字段构造单子规则。 */
function condDefsToGroups(defs) {
  return (defs || []).map(g => ({
    name: g.name || "",
    rules: Array.isArray(g.rules) && g.rules.length
      ? g.rules.map(s => ({ cond: s.cond || "", key_seq: s.key_seq || "", omit_seq: s.omit_seq || "",
                            ignore_seq: s.ignore_seq || "" }))
      : [{ cond: g.cond || "", key_seq: g.key_seq || "", omit_seq: g.omit_seq || "",
           ignore_seq: g.ignore_seq || "" }],
  }));
}
/* 编辑器形状 → 提交体：过滤全空子规则（cond 为空）与无有效子规则的组；只发 rules 数组新形状 */
function groupsToPayload(groups) {
  return (groups || [])
    .map(g => ({
      name: (g.name || "").trim(),
      rules: (g.rules || []).filter(s => (s.cond || "").trim()).map(s => ({
        cond: s.cond.trim(),
        key_seq: (s.key_seq || "").trim() || null,
        omit_seq: (s.omit_seq || "").trim() || null,
        ignore_seq: (s.ignore_seq || "").trim() || null })),
    }))
    .filter(g => g.rules.length);
}
function newSubRule() { return { cond: "", key_seq: "", omit_seq: "", ignore_seq: "" }; }

/* AppDialog：全局确认/输入模态（Esc 取消、Enter 确认，输入模式自动聚焦全选） */
const AppDialog = {
  setup() {
    const inputEl = ref(null);
    const d = dialogState;
    function onKey(e) {
      if (!d.open) return;
      if (e.key === "Escape") { e.preventDefault(); settleDialog(d.mode === "input" ? null : false); }
      else if (e.key === "Enter") {
        e.preventDefault();
        settleDialog(d.mode === "input" ? d.value : true);
      }
    }
    watch(() => d.open, (open) => {
      if (open) {
        window.addEventListener("keydown", onKey, true);
        if (d.mode === "input") nextTick(() => {
          if (inputEl.value) { inputEl.value.focus(); inputEl.value.select(); }
        });
      } else {
        window.removeEventListener("keydown", onKey, true);
      }
    });
    return { d, inputEl, ok: () => settleDialog(d.mode === "input" ? d.value : true),
             cancel: () => settleDialog(d.mode === "input" ? null : false) };
  },
  template: `
  <div class="modal-mask" v-if="d.open" @click.self="cancel">
    <div class="modal modal-sm" role="dialog" aria-modal="true">
      <div class="modal-head">{{ d.title }}
        <button class="modal-x" @click="cancel" title="关闭" aria-label="关闭">✕</button></div>
      <div class="modal-body">
        <div class="dialog-msg" v-if="d.message">{{ d.message }}</div>
        <input v-if="d.mode === 'input'" ref="inputEl" v-model="d.value" class="dialog-input"
               :placeholder="d.placeholder" spellcheck="false"
               @keydown.enter.prevent="ok" />
      </div>
      <div class="modal-foot">
        <button class="btn ghost dialog-btn" @click="cancel">取消</button>
        <button class="btn dialog-btn" :class="{ danger: d.danger }" @click="ok">{{ d.okText }}</button>
      </div>
    </div>
  </div>`,
};

/* AppToast：全局轻提示（成功/失败） */
const AppToast = {
  setup() { return { t: toastState }; },
  template: `
  <transition name="toast">
    <div v-if="t.open" class="toast-app" :class="t.type">{{ t.message }}</div>
  </transition>`,
};

/* AppBusy：全局加载遮罩（提交批次 → 秒跳结果页的过渡反馈，需求①），不可点击关闭 */
const busyState = reactive({ open: false, message: "" });
function showBusy(message) { busyState.message = message || "处理中…"; busyState.open = true; }
function hideBusy() { busyState.open = false; }
const AppBusy = {
  setup() { return { b: busyState }; },
  template: `
  <div class="modal-mask" v-if="b.open">
    <div class="modal modal-sm busy-box" role="alert" aria-live="polite">
      <div class="spinner" aria-hidden="true"></div>
      <div class="busy-msg">{{ b.message }}</div>
    </div>
  </div>`,
};

/* AppChoice：全局多选一模态（增量后置的「稍后填写 / 放弃增量」分流等场景）。
   askChoice({title, message, choices:[{key,label,danger}]}) → Promise<key|null>（Esc/关闭=取消） */
const choiceState = reactive({ open: false, title: "", message: "", choices: [], _resolve: null });
function askChoice(opts) {
  opts = opts || {};
  return new Promise(resolve => {
    Object.assign(choiceState, { open: true, title: opts.title || "请选择",
      message: opts.message || "", choices: opts.choices || [], _resolve: resolve });
  });
}
function settleChoice(key) {
  if (!choiceState.open) return;
  choiceState.open = false;
  const r = choiceState._resolve;
  choiceState._resolve = null;
  if (r) r(key);
}
const AppChoice = {
  setup() {
    const c = choiceState;
    function onKey(e) {
      if (!c.open) return;
      if (e.key === "Escape") { e.preventDefault(); settleChoice(null); }
    }
    watch(() => c.open, (open) => {
      if (open) window.addEventListener("keydown", onKey, true);
      else window.removeEventListener("keydown", onKey, true);
    });
    return { c, pick: settleChoice };
  },
  template: `
  <div class="modal-mask" v-if="c.open" @click.self="pick(null)">
    <div class="modal modal-sm" role="dialog" aria-modal="true">
      <div class="modal-head">{{ c.title }}
        <button class="modal-x" @click="pick(null)" title="关闭" aria-label="关闭">✕</button></div>
      <div class="modal-body">
        <div class="dialog-msg" v-if="c.message">{{ c.message }}</div>
      </div>
      <div class="modal-foot choice-foot">
        <button v-for="ch in c.choices" :key="ch.key" class="btn dialog-btn"
                :class="{ danger: ch.danger, primary: ch.primary }" @click="pick(ch.key)">{{ ch.label }}</button>
        <button class="btn ghost dialog-btn" @click="pick(null)">取消</button>
      </div>
    </div>
  </div>`,
};

/* PageHeader：统一页头（返回 + 页标题 + 徽标插槽 + 页级操作插槽 + 可选副标题行）。
   全站详情页/功能页共用，替代各自重复的「← 返回…」按钮行，建立一致的页面身份层级。 */
const PageHeader = {
  props: { backText: String, title: String, sub: String },
  emits: ["back"],
  template: `
  <div class="page-head">
    <button v-if="backText" class="page-back" @click="$emit('back')">← {{ backText }}</button>
    <div class="page-title">{{ title }}<slot name="meta"></slot></div>
    <div class="spacer"></div>
    <div class="page-actions"><slot name="actions"></slot></div>
    <div class="page-sub" v-if="sub">{{ sub }}</div>
  </div>`,
};

/* ---------- 轻量 Markdown 渲染（无依赖、先转义后渲染，防 XSS） ---------- */
function mdEscape(s) {
  return String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
}
function mdInline(s) {
  // s 已 HTML 转义；以下仅注入我们自己的安全标签
  s = s.replace(/`([^`]+)`/g, (m, c) => "<code>" + c + "</code>");
  s = s.replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
  s = s.replace(/__([^_]+)__/g, "<strong>$1</strong>");
  s = s.replace(/(^|[^*])\*([^*\n]+)\*/g, "$1<em>$2</em>");
  s = s.replace(/\[([^\]]+)\]\((https?:\/\/[^)\s]+)\)/g,
                '<a href="$2" target="_blank" rel="noopener noreferrer">$1</a>');
  return s;
}
function renderMarkdown(src) {
  if (!src) return "";
  const lines = String(src).replace(/\r\n/g, "\n").split("\n");
  let html = "", i = 0, inCode = false, codeBuf = [], listType = null, listBuf = [];
  const flushList = () => {
    if (listType) { html += "<" + listType + ">" + listBuf.join("") + "</" + listType + ">"; listType = null; listBuf = []; }
  };
  while (i < lines.length) {
    const line = lines[i];
    if (/^\s*```/.test(line)) {
      if (!inCode) { flushList(); inCode = true; codeBuf = []; }
      else { html += '<pre class="md-code">' + codeBuf.map(mdEscape).join("\n") + "</pre>"; inCode = false; }
      i++; continue;
    }
    if (inCode) { codeBuf.push(line); i++; continue; }
    const esc = mdEscape(line);
    const h = esc.match(/^(#{1,6})\s+(.*)$/);
    if (h) { flushList(); const n = h[1].length; html += "<h" + n + ' class="md-h">' + mdInline(h[2]) + "</h" + n + ">"; i++; continue; }
    if (/^\s*([-*_])\1\1+\s*$/.test(line)) { flushList(); html += "<hr/>"; i++; continue; }
    const ul = esc.match(/^\s*[-*+]\s+(.*)$/);
    if (ul) { if (listType !== "ul") { flushList(); listType = "ul"; } listBuf.push("<li>" + mdInline(ul[1]) + "</li>"); i++; continue; }
    const ol = esc.match(/^\s*\d+\.\s+(.*)$/);
    if (ol) { if (listType !== "ol") { flushList(); listType = "ol"; } listBuf.push("<li>" + mdInline(ol[1]) + "</li>"); i++; continue; }
    if (/^\s*$/.test(line)) { flushList(); i++; continue; }
    flushList();
    const para = [esc]; i++;
    while (i < lines.length && !/^\s*$/.test(lines[i]) && !/^\s*```/.test(lines[i])
           && !/^#{1,6}\s+/.test(lines[i]) && !/^\s*[-*+]\s+/.test(lines[i]) && !/^\s*\d+\.\s+/.test(lines[i])) {
      para.push(mdEscape(lines[i])); i++;
    }
    html += "<p>" + para.map(mdInline).join("<br/>") + "</p>";
  }
  if (inCode) html += '<pre class="md-code">' + codeBuf.map(mdEscape).join("\n") + "</pre>";
  flushList();
  return html;
}

/* ---------- 主流大模型 provider 预设（OpenAI 兼容接口） ---------- */
const AI_PROVIDERS = [
  { id: "anthropic", name: "Anthropic Claude（原生）", base_url: "https://api.anthropic.com", protocol: "anthropic",
    models: ["claude-sonnet-4-5", "claude-opus-4-1", "claude-3-7-sonnet-latest", "claude-3-5-haiku-latest"] },
  { id: "anthropic_oai", name: "Anthropic Claude（OpenAI 兼容）", base_url: "https://api.anthropic.com/v1", protocol: "openai",
    models: ["claude-sonnet-4-5", "claude-opus-4-1", "claude-3-7-sonnet-latest", "claude-3-5-haiku-latest"] },
  { id: "openai", name: "OpenAI", base_url: "https://api.openai.com/v1",
    models: ["gpt-4o-mini", "gpt-4o", "gpt-4.1", "gpt-4.1-mini", "o3-mini", "o4-mini"] },
  { id: "deepseek", name: "DeepSeek", base_url: "https://api.deepseek.com/v1",
    models: ["deepseek-chat", "deepseek-reasoner"] },
  { id: "qwen", name: "通义千问 (DashScope)", base_url: "https://dashscope.aliyuncs.com/compatible-mode/v1",
    models: ["qwen-max", "qwen-plus", "qwen-turbo", "qwen2.5-72b-instruct"] },
  { id: "zhipu", name: "智谱 GLM（glm-4-flash 免费）", base_url: "https://open.bigmodel.cn/api/paas/v4",
    models: ["glm-4-flash", "glm-4-flashx", "glm-4-air", "glm-4-plus", "glm-4"] },
  { id: "siliconflow", name: "硅基流动 SiliconFlow（含免费档）", base_url: "https://api.siliconflow.cn/v1",
    models: ["Qwen/Qwen2.5-7B-Instruct", "THUDM/glm-4-9b-chat", "Qwen/Qwen2.5-72B-Instruct", "deepseek-ai/DeepSeek-V3"] },
  { id: "groq", name: "Groq（免费档·需境外网络）", base_url: "https://api.groq.com/openai/v1",
    models: ["llama-3.3-70b-versatile", "llama-3.1-8b-instant", "gemma2-9b-it"] },
  { id: "gemini", name: "Google Gemini（免费档·需境外网络）", base_url: "https://generativelanguage.googleapis.com/v1beta/openai",
    models: ["gemini-2.0-flash", "gemini-1.5-flash", "gemini-1.5-pro"] },
  { id: "openrouter", name: "OpenRouter（含 :free 模型·需境外网络）", base_url: "https://openrouter.ai/api/v1",
    models: ["deepseek/deepseek-chat-v3:free", "meta-llama/llama-3.3-70b-instruct:free", "google/gemini-2.0-flash-exp:free"] },
  { id: "moonshot", name: "Moonshot (Kimi)", base_url: "https://api.moonshot.cn/v1",
    models: ["moonshot-v1-8k", "moonshot-v1-32k", "moonshot-v1-128k"] },
  { id: "baichuan", name: "百川", base_url: "https://api.baichuan-ai.com/v1",
    models: ["Baichuan4", "Baichuan3-Turbo"] },
  { id: "minimax", name: "MiniMax", base_url: "https://api.minimax.chat/v1",
    models: ["abab6.5s-chat", "abab6.5-chat"] },
  { id: "ollama", name: "Ollama（本地·完全免费）", base_url: "http://localhost:11434/v1",
    models: ["qwen2.5", "deepseek-r1", "llama3.1", "glm4", "gemma2"] },
  { id: "custom", name: "自定义", base_url: "", models: [] },
];

/* ---------- 字符级差异（前端实时计算，后端不存 opcodes） ---------- */
// 基于 LCS 的 opcode 生成，输出 difflib 风格 [tag,i1,i2,j1,j2]；
// 仅对当前展示的差异单元格计算，单元格通常很短，开销可忽略。
function computeOpcodes(a, b) {
  const n = a.length, m = b.length;
  if (n === 0 && m === 0) return [["equal", 0, 0, 0, 0]];
  // 超长单元格退化为前后缀对齐，避免 O(n*m) 过大
  if (n * m > 40000) {
    let p = 0; while (p < n && p < m && a[p] === b[p]) p++;
    let s = 0; while (s < n - p && s < m - p && a[n - 1 - s] === b[m - 1 - s]) s++;
    const ops = [];
    if (p) ops.push(["equal", 0, p, 0, p]);
    if (n - p - s > 0) ops.push(["delete", p, n - s, p, p]);
    if (m - p - s > 0) ops.push(["insert", n - s, n - s, p, m - s]);
    if (s) ops.push(["equal", n - s, n, m - s, m]);
    return ops.length ? ops : [["equal", 0, n, 0, m]];
  }
  const dp = [];
  for (let i = 0; i <= n; i++) dp.push(new Int32Array(m + 1));
  for (let i = n - 1; i >= 0; i--)
    for (let j = m - 1; j >= 0; j--)
      dp[i][j] = a[i] === b[j] ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
  const raw = [];
  let i = 0, j = 0;
  const push = (tag, i1, i2, j1, j2) => {
    const last = raw[raw.length - 1];
    if (last && last[0] === tag) { last[2] = i2; last[4] = j2; }
    else raw.push([tag, i1, i2, j1, j2]);
  };
  while (i < n && j < m) {
    if (a[i] === b[j]) { push("equal", i, i + 1, j, j + 1); i++; j++; }
    else if (dp[i + 1][j] >= dp[i][j + 1]) { push("delete", i, i + 1, j, j); i++; }
    else { push("insert", i, i, j, j + 1); j++; }
  }
  if (i < n) push("delete", i, n, j, j);
  if (j < m) push("insert", i, i, j, m);
  return raw.length ? raw : [["equal", 0, n, 0, m]];
}

/* ---------- 字符级差异分段 ---------- */
// side: 'a' 用 i 区间(删除/替换/相等)；'b' 用 j 区间(插入/替换/相等)
function segments(value, opcodes, side) {
  if (!opcodes || !opcodes.length) return [{ text: value, cls: "" }];
  const out = [];
  for (const op of opcodes) {
    const [tag, i1, i2, j1, j2] = op;
    if (tag === "equal") {
      out.push({ text: value.slice(side === "a" ? i1 : j1, side === "a" ? i2 : j2), cls: "" });
    } else if (tag === "replace") {
      const t = side === "a" ? value.slice(i1, i2) : value.slice(j1, j2);
      if (t) out.push({ text: t, cls: "seg-rep" });
    } else if (tag === "delete") {
      if (side === "a") { const t = value.slice(i1, i2); if (t) out.push({ text: t, cls: "seg-del" }); }
    } else if (tag === "insert") {
      if (side === "b") { const t = value.slice(j1, j2); if (t) out.push({ text: t, cls: "seg-ins" }); }
    }
  }
  return out.length ? out : [{ text: "", cls: "" }];
}

/* ---------- 序列输入框（自动换行 + 列号-列名 tips；支持 OMITSEQ 复合 token「107-1B」
   ——CTIS 动态栏位子字段跳过：悬停显示「父列号-子编号 — 子字段名（取自已导入的解析配置）」） ---------- */
// 子字段名查询缓存（跨实例共享；失败置空串避免反复请求）
const seqSubNameCache = {}; // "107-1B" -> itemName | ""
async function seqSubName(colSeq, code) {
  const key = colSeq + "-" + code.toUpperCase();
  if (key in seqSubNameCache) return seqSubNameCache[key];
  seqSubNameCache[key] = "";
  try {
    const r = await api("/api/ctis-dyn/label?col_seq=" + encodeURIComponent(colSeq)
        + "&code=" + encodeURIComponent(code));
    seqSubNameCache[key] = r.name || "";
  } catch (e) { /* 未导入/接口不可用：显示（无字段名映射） */ }
  return seqSubNameCache[key];
}
const SeqField = {
  props: ["label", "modelValue", "columnNames", "readonly", "placeholder"],
  emits: ["update:modelValue"],
  setup(props, { emit }) {
    const show = ref(false);
    const SUB_TOKEN = /^(\d+)-([0-9A-Za-z]+)$/;
    const parsed = computed(() => {
      const names = props.columnNames || [];
      const out = [];
      for (const tok of String(props.modelValue || "").split("/")) {
        const t = tok.trim();
        if (!t) continue;
        const sm = SUB_TOKEN.exec(t);
        if (sm) { // 复合 token：CTIS 动态栏位子字段（名称异步取回，item 对象引用保持响应式）
          const item = { sub: sm[1] + "-" + sm[2], col: parseInt(sm[1], 10), name: "", isSub: true };
          out.push(item);
          seqSubName(sm[1], sm[2]).then(n => { item.name = n; });
          continue;
        }
        const n = parseInt(t, 10);
        if (!n) continue;
        out.push({ col: n, name: (names[n - 1] || ""), isSub: false });
      }
      return out;
    });
    function autosize(el) { if (el) { el.style.height = "auto"; el.style.height = Math.min(el.scrollHeight, 160) + "px"; } }
    function onInput(e) { emit("update:modelValue", e.target.value); autosize(e.target); }
    return { show, parsed, onInput, autosize };
  },
  template: `
  <div class="field mono seq-field">
    <label>{{ label }}
      <span class="tips-ico" @mouseenter="show=true" @mouseleave="show=false" tabindex="0">ⓘ
        <div class="tips-pop" v-if="show" @mouseenter="show=true">
          <div class="tips-title">列号 — 列名</div>
          <div class="tips-empty" v-if="!parsed.length">（填入列号后在此解析）</div>
          <div class="tips-row" v-for="p in parsed" :key="p.isSub ? ('sub-' + p.sub) : p.col">
            <span class="tc">{{ p.isSub ? p.sub : p.col }}</span><span class="tn">{{ p.name || '（无列名映射）' }}</span>
          </div>
        </div>
      </span>
    </label>
    <textarea rows="1" wrap="soft" :value="modelValue" :readonly="readonly" :placeholder="placeholder"
              @input="onInput" @focus="e=>autosize(e.target)" ref="ta"></textarea>
  </div>`,
};

/* ---------- 文本连接对比（双向外联：补充槽位原生追加在原文之后，差异只高亮不计数） ---------- */
const CUSTOM_JOIN_FIELDS = ["join_key_pattern", "join_scene61_key_pattern", "join_file_pattern",
  "join_fetch_seq", "join_target_key_seq", "join_dir_a", "join_dir_b", "join_label",
  "join_delimiter", "join_encoding", "join_trailer_prefix"];
const STD_JOIN_FIELDS = ["join_key_seq", "join_target_key_seq", "join_fetch_seq",
  "join_file_pattern", "join_dir_a", "join_dir_b", "join_label", "join_delimiter",
  "join_encoding", "join_trailer_prefix"];
const COMMON_JOIN_FIELDS = ["join_file_pattern", "join_fetch_seq", "join_target_key_seq",
  "join_dir_a", "join_dir_b", "join_label", "join_delimiter", "join_encoding", "join_trailer_prefix"];

function linkCountOf(join) {
  const cols = (join && (join.fetch_columns || join.fetchColumns)) || [];
  return Array.isArray(cols) ? cols.length : 0;
}
function linkHeadersOf(join) {
  const cols = (join && (join.fetch_columns || join.fetchColumns)) || [];
  const names = (join && (join.fetch_names || join.fetchNames)) || [];
  const out = [];
  for (let i = 0; i < cols.length; i++) {
    out.push("关联·" + (names[i] || ("栏位" + (cols[i] != null ? cols[i] : (i + 1)))));
  }
  return out;
}
function linkLocalIndexOf(row, join, i) {
  const k = linkCountOf(join);
  if (!row || !row.link || k <= 0) return -1;
  const arr = row.a_cols || row.b_cols || [];
  const loc = i - (arr.length - k);
  return loc >= 0 && loc < k ? loc : -1;
}
function linkDiffSetOf(row) {
  const d = (row && row.link && (row.link.diff_cols || row.link.diffCols)) || [];
  return new Set(d);
}
function linkHintsOf(row) {
  const lk = row && row.link;
  if (!lk) return [];
  const out = [];
  const as = lk.a_state || lk.aState || "none";
  const bs = lk.b_state || lk.bState || "none";
  const err = lk.error || "";
  const ad = lk.a_dup || lk.aDup || 0, bd = lk.b_dup || lk.bDup || 0;
  if (as === "miss" && bs === "miss") out.push({ cls: "miss", text: "外联A/B未命中", title: err || "两侧外联均未找到对应键记录" });
  else if (as === "miss") out.push({ cls: "miss", text: "外联A未命中", title: err || "A 侧外联未找到对应键记录" });
  else if (bs === "miss") out.push({ cls: "miss", text: "外联B未命中", title: err || "B 侧外联未找到对应键记录" });
  else if (err) out.push({ cls: "miss", text: "外联告警", title: err });
  if (ad > 0 || bd > 0) out.push({ cls: "multi", text: "外联多行·取首条", title: "匹配多条外联记录仅取第一条（A多 " + ad + " / B多 " + bd + "）" });
  const nd = linkDiffSetOf(row).size;
  if (nd > 0) out.push({ cls: "ldiff", text: "外联差异×" + nd + "（不计）", title: "外联补充差异已高亮，不计入行状态与差异统计" });
  return out;
}
function linkSummaryLine(j, modeLabel) {
  if (!j) return "";
  const name = j.label || j.file_pattern || j.filePattern || "外联";
  return "🔗 文本连接对比（" + modeLabel + "）：" + name
    + " · 参与 " + (j.total || 0) + " 行"
    + " · A侧命中 " + (j.a_hit || 0) + " / 未命中 " + (j.a_miss || 0)
    + " · B侧命中 " + (j.b_hit || 0) + " / 未命中 " + (j.b_miss || 0)
    + " · 外联差异 " + (j.diff_highlight_rows || 0) + " 行（仅高亮不计差异）"
    + ((j.multi_rows || 0) ? " · 多行告警 " + j.multi_rows + " 行" : "");
}
function seqFromCols(cols) {
  return Array.isArray(cols) ? cols.map(x => Number(x) + 1).join("/") : "";
}
function fillJoinForm(form, fields, c, enFlag) {
  const en = enFlag !== undefined ? enFlag : !!(c && c.join_enabled);
  for (const k of fields) {
    const v = c ? c[k] : null;
    if (!en) { form[k] = ""; continue; }
    form[k] = (k === "join_delimiter" || k === "join_trailer_prefix")
      ? (v != null ? v : "") : (v != null ? String(v) : "");
  }
}
function joinBodyFields(form, fields, enabledFlag) {
  const en = enabledFlag !== undefined ? enabledFlag : !!form.join_enabled;
  const o = {};
  for (const k of fields) o[k] = en ? (form[k] != null ? form[k] : "") : "";
  return o;
}

/* ---------- 记录行组件 ---------- */
const RecordRow = {
  props: ["row", "skipSet", "columnNames", "sourceA", "sourceB", "forceOpen", "forceCollapse", "defaultOpen", "note", "supportsNote", "dynCols", "monitorMap", "condTips", "join"],
  emits: ["save-note"],
  setup(props, { emit }) {
    const localOpen = ref(!!props.defaultOpen);
    const isOpen = computed(() => localOpen.value || props.forceOpen);
    const toggle = () => { localOpen.value = !localOpen.value; };
    // 收起全部信号：父级 bump forceCollapse 时强制收起本行
    watch(() => props.forceCollapse, () => { localOpen.value = false; });
    const { rootRef } = useScrollSync(); // A/B 两侧 .cv 横向滚动联动
    const colName = (i) => (props.columnNames && props.columnNames[i]) ? props.columnNames[i] : "";

    // ---- CTIS 动态栏位（虚拟子列）----
    const VBASE = 1000000;
    const dynDescByIndex = computed(() => {
      const m = {};
      for (const d of (props.dynCols || [])) m[d.index] = d;
      return m;
    });
    const dynParentSet = computed(() => new Set((props.dynCols || []).map(d => d.parent_col)));
    const isDynCol = (i) => dynParentSet.value.has(i) && (props.row.dyn || []).some(v => v.c === i);
    const dynSubs = (i) => (props.row.dyn || []).filter(v => v.c === i);
    function dynDesc(idx) { return dynDescByIndex.value[idx]; }
    function dynSubLabel(idx) {
      const d = dynDesc(idx);
      return d ? (d.parent_label + '-' + d.sub) : String(idx);
    }
    function dynTitle(idx) {
      const d = dynDesc(idx);
      if (!d) return '';
      const parts = ['字段名称：' + (d.dyn_name || '—')];
      parts.push('数据项名称：' + (d.item_name || d.sub));
      return parts.join('\n');
    }
    // 子栏位字符级高亮：差异子项按 a/b 对计算 opcodes，相等子项原样
    function dynSegs(v, side) {
      if (!diffSet.value.has(v.idx)) return [{ text: (side === 'a' ? v.a : v.b) || "", cls: "" }];
      const a = v.a || "", b = v.b || "";
      return segments(side === "a" ? a : b, computeOpcodes(a, b), side);
    }
    const dynDiffOf = (i) => dynSubs(i).some(v => diffSet.value.has(v.idx));
    // 差异列标签：虚拟子列 → 107-1B；真实列 → N·名称；关注栏位（字段类型 1~4）加 [X-YYYY] 前缀
    function monitorPrefix(c) {
      const f = (props.monitorMap || {})[c + 1];
      return (f && f.field_type >= 1 && f.field_type <= 4) ? "[" + f.field_type + "-" + (f.type_label || "") + "]" : "";
    }
    function diffColLabel(c) {
      if (c >= VBASE) return dynSubLabel(c);
      const base = colName(c) ? (c + 1) + '·' + colName(c) : String(c + 1);
      return monitorPrefix(c) + base;
    }
    // 明细网格字段名：差异栏位且为关注栏位时同样加前缀（未参与差异的关注栏位不加）
    function gridFieldName(i) {
      const c = i - 1;
      const loc = linkLocalIndexOf(props.row, props.join, c);
      if (loc >= 0) {
        const hs = linkHeadersOf(props.join);
        return hs[loc] || ("关联·栏位" + (loc + 1));
      }
      const name = colName(c) || "";
      return diffSet.value.has(c) ? monitorPrefix(c) + name : name;
    }

    // ---- 记录评议(note) ----
    const noteEditing = ref(false);
    const noteDraft = ref("");
    const hasNote = computed(() => !!(props.note && String(props.note).trim()));
    function openNote() { noteDraft.value = props.note || ""; noteEditing.value = true; }
    function cancel() { noteEditing.value = false; }
    function saveNote() { emit("save-note", { key: props.row.key, note: noteDraft.value }); noteEditing.value = false; }
    function delNote() { emit("save-note", { key: props.row.key, note: "" }); noteEditing.value = false; }

    const diffSet = computed(() => new Set(props.row.diff_cols || []));

    // ---- 条件对比徽章（CONDn / 默认）：作业开启条件对比（condTips 非空）时每行展示 ----
    // row.cond = 0-based 组号（API 仅条件组行携带）；缺省 = 默认兜底组（tooltip 取末位）
    const condBadge = computed(() =>
      (props.condTips || []).length ? (props.row.cond !== undefined && props.row.cond !== null
        ? "COND" + (props.row.cond + 1) : "默认") : null);
    const condTip = computed(() => {
      if (!condBadge.value) return "";
      const tips = props.condTips || [];
      return tips[props.row.cond !== undefined && props.row.cond !== null ? props.row.cond : tips.length - 1] || "";
    });

    const present = computed(() => props.row.a_cols || props.row.b_cols || []);
    const maxLen = computed(() => Math.max(
      (props.row.a_cols || []).length, (props.row.b_cols || []).length, present.value.length
    ));

    // 某侧的列内容；equal 行 b 隐含等于 a
    function sideCols(side) {
      const r = props.row;
      if (side === "a") {
        if (r.a_cols) return r.a_cols;
        if (r.status === "unmatched_b") return null; // A 缺失
        return r.b_cols; // 理论不发生
      } else {
        if (r.b_cols) return r.b_cols;
        if (r.status === "equal") return r.a_cols;     // 隐含相等
        if (r.status === "unmatched_a") return null;   // B 缺失
        return null;
      }
    }

    const linkDiffSet = computed(() => linkDiffSetOf(props.row));
    function lineClass(side, i) {
      const cls = [];
      if (props.skipSet.has(i)) cls.push("skip");
      if (diffSet.value.has(i) || (isDynCol(i) && dynDiffOf(i))) cls.push("diff");
      if (linkDiffSet.value.has(i)) cls.push("diff", "link-diff");
      return cls;
    }

    // 返回某侧某列的分段（用于字符级高亮）；差异列/外联补充差异列实时计算 opcodes
    function cellSegs(side, i, val) {
      if (diffSet.value.has(i) || linkDiffSet.value.has(i)) {
        const a = props.row.a_cols ? (props.row.a_cols[i] || "") : "";
        const b = props.row.b_cols ? (props.row.b_cols[i] || "") : "";
        return segments(side === "a" ? a : b, computeOpcodes(a, b), side);
      }
      return [{ text: val, cls: "" }];
    }

    const hasNames = computed(() => Array.isArray(props.columnNames) && props.columnNames.some(n => n));
    const linkHints = computed(() => linkHintsOf(props.row));
    return { isOpen, toggle, rootRef, sideCols, lineClass, cellSegs, maxLen, colName, gridFieldName, hasNames,
             isDynCol, dynSubs, dynSegs, dynSubLabel, dynTitle, dynDiffOf, diffColLabel,
             condBadge, condTip, linkHints,
             noteEditing, noteDraft, hasNote, openNote, cancel, saveNote, delNote };
  },
  template: `
  <div class="rec" ref="rootRef" :class="['s-' + row.status, isOpen ? 'open' : '', hasNote ? 'has-note' : '']">
    <div class="rec-head" @click="toggle">
      <span class="caret">▶</span>
      <span v-if="condBadge" class="tag cond-badge" :title="condTip">{{ condBadge }}</span>
      <span class="key">{{ keyText(row.key) }}</span>
      <span class="tag" :class="row.status">{{ statusLabel(row.status) }}</span>
      <span class="meta" v-if="row.diff_cols && row.diff_cols.length">差异列: {{ row.diff_cols.map(diffColLabel).join(', ') }}</span>
      <span v-for="(h, hi) in linkHints" :key="'lh' + hi" class="join-mark link-tag" :class="h.cls" :title="h.title">{{ h.text }}</span>
      <span class="rec-fill"></span>
      <button v-if="supportsNote" class="note-mark" :class="{ has: hasNote }" @click.stop="openNote"
              :title="hasNote ? '查看/编辑评议' : '添加评议'">{{ hasNote ? '📝 已评议' : '✏️ 评议' }}</button>
    </div>
    <!-- 评议编辑器 / 展示（独立于明细展开） -->
    <div class="note-editor" v-if="supportsNote && noteEditing" @click.stop>
      <textarea v-model="noteDraft" rows="2" placeholder="对该记录的评议 / 分析结论…"></textarea>
      <div class="note-actions">
        <button class="mini-btn" @click="saveNote">保存</button>
        <button class="mini-btn danger" v-if="hasNote" @click="delNote">删除</button>
        <button class="mini-btn" @click="cancel">取消</button>
      </div>
    </div>
    <div class="note-show" v-else-if="supportsNote && hasNote" @click.stop="openNote" title="点击编辑评议">📝 {{ note }}</div>
    <div class="rec-body" v-if="isOpen">
      <!-- 行主序网格：同一行的 字段/A/B 三格处于同一网格行，超长内容在格内横向滚动且整行等高对齐 -->
      <div class="recgrid" :class="{ 'with-names': hasNames }">
        <div class="ghdr field" v-if="hasNames">字段</div>
        <div class="ghdr" :class="sideClass('a')">{{ sourceA || 'A' }}<span class="absent-note" v-if="!sideCols('a')"> · {{ sourceA || 'A' }} 中无此键</span></div>
        <div class="ghdr" :class="sideClass('b')">{{ sourceB || 'B' }}<span class="absent-note" v-if="!sideCols('b')"> · {{ sourceB || 'B' }} 中无此键</span></div>
        <template v-for="i in maxLen" :key="i">
          <div class="gcell field" v-if="hasNames" :class="{ diff: lineClass('a', i-1).includes('diff') }">
            <span class="ci">{{ i }}</span><span class="nm">{{ gridFieldName(i) }}</span>
            <span class="dyn-mark" v-if="isDynCol(i-1)" title="CTIS 动态栏位：已按 ~~ 编号展开为子栏位">⧉</span>
          </div>
          <div class="gcell" :class="[lineClass('a', i-1), sideClass('a'), 'col-a']">
            <template v-if="sideCols('a')">
              <span class="ci">{{ i }}</span>
              <div class="dynsubs" v-if="isDynCol(i-1)">
                <div v-for="v in dynSubs(i-1)" :key="v.idx" class="dynsub" :class="{ diff: row.diff_cols.includes(v.idx) }">
                  <span class="dyn-chip" :title="dynTitle(v.idx)">{{ dynSubLabel(v.idx) }}</span>
                  <span class="cv"><span v-for="(s,si) in dynSegs(v,'a')" :key="si" :class="s.cls">{{ s.text }}</span></span>
                </div>
              </div>
              <span class="cv" v-else><span v-for="(s,si) in cellSegs('a', i-1, (sideCols('a')[i-1]||''))" :key="si" :class="s.cls">{{ s.text }}</span></span>
            </template>
          </div>
          <div class="gcell" :class="[lineClass('b', i-1), sideClass('b'), 'col-b']">
            <template v-if="sideCols('b')">
              <span class="ci">{{ i }}</span>
              <div class="dynsubs" v-if="isDynCol(i-1)">
                <div v-for="v in dynSubs(i-1)" :key="v.idx" class="dynsub" :class="{ diff: row.diff_cols.includes(v.idx) }">
                  <span class="dyn-chip" :title="dynTitle(v.idx)">{{ dynSubLabel(v.idx) }}</span>
                  <span class="cv"><span v-for="(s,si) in dynSegs(v,'b')" :key="si" :class="s.cls">{{ s.text }}</span></span>
                </div>
              </div>
              <span class="cv" v-else><span v-for="(s,si) in cellSegs('b', i-1, (sideCols('b')[i-1]||''))" :key="si" :class="s.cls">{{ s.text }}</span></span>
            </template>
          </div>
        </template>
      </div>
    </div>
  </div>`,
  methods: {
    keyText(k) {
      // 组合主键分隔符（0x1F）在导出 CSV 与界面统一显示为 ':'（导出层 CsvExporter.displayKey 同规则）
      return (k || "").split(String.fromCharCode(31)).join(":") || "(空键)";
    },
    statusLabel(s) {
      const a = this.sourceA || "A", b = this.sourceB || "B";
      return { equal: "完全匹配", diff: "有差异", unmatched_a: "仅" + a + "存在", unmatched_b: "仅" + b + "存在" }[s] || s;
    },
    sideClass(side) {
      const r = this.row;
      if (r.status === "unmatched_a") return side === "a" ? "present" : "absent";
      if (r.status === "unmatched_b") return side === "b" ? "present" : "absent";
      return "";
    },
  },
};

/* ---------- 分区面板组件 ---------- */
const ZonePanel = {
  components: { RecordRow },
  props: ["jobId", "zone", "label", "total", "skipSet", "columnNames", "sourceA", "sourceB",
          "openByDefault", "recordsOpen", "pageSize", "exportUrl", "exportLabel", "dynCols",
          "supportsNote", "notes", "noteCount", "extQuery", "extQueryNonce", "notesNonce", "monitorMap", "extraExports", "condTips", "join"],
  emits: ["save-note"],
  setup(props, { emit }) {
    const open = ref(!!props.openByDefault);
    const rows = ref([]);
    const loading = ref(false);
    const allOpen = ref(false);
    const collapseNonce = ref(0);   // bump 触发各行强制收起
    const pageSize = ref(props.pageSize ? +props.pageSize : 10);
    const page = ref(1);
    const q = ref("");
    const noteFilter = ref("");      // "" | "has" | "none"
    const filteredTotal = ref(0);
    const needFirst = ref(false);    // 过滤刚触发、尚未取得首页（total 未知，不应被守卫拦截）

    // 是否处于过滤态（按键值搜索 或 note 筛选）
    const active = computed(() => !!q.value.trim() || noteFilter.value !== "");
    const total = computed(() => active.value ? filteredTotal.value : props.total);
    const fullTotal = computed(() => props.total || 0);
    const totalPages = computed(() => Math.max(1, Math.ceil((total.value || 0) / pageSize.value)));
    // note 计数（来自父级按分区统计）
    const hasNoteCount = computed(() => props.noteCount || 0);
    const noNoteCount = computed(() => Math.max(0, (props.total || 0) - hasNoteCount.value));

    // 取第 p 页（替换当前页，非追加）；p 越界自动夹到 [1, totalPages]
    async function loadPage(p) {
      if (loading.value) return;
      const tp = totalPages.value;
      const np = Math.min(Math.max(1, (p | 0) || 1), tp);
      loading.value = true;
      try {
        const off = (np - 1) * pageSize.value;
        let url = `/api/jobs/${props.jobId}/result?zone=${props.zone}&offset=${off}&limit=${pageSize.value}`;
        if (q.value.trim()) url += `&q=${encodeURIComponent(q.value)}`;
        if (noteFilter.value) url += `&note=${noteFilter.value}`;
        const res = await api(url);
        if (active.value) filteredTotal.value = res.total;
        rows.value = res.rows;            // 替换当前页
        page.value = np;
        allOpen.value = false; collapseNonce.value++;   // 新页默认折叠
        needFirst.value = false;
      } finally { loading.value = false; }
    }
    // 过滤条件变化时重置到第 1 页重取
    async function reload() {
      rows.value = []; filteredTotal.value = 0; page.value = 1;
      open.value = true; needFirst.value = active.value;
      await loadPage(1);
    }
    function prevPage() { if (page.value > 1) loadPage(page.value - 1); }
    function nextPage() { if (page.value < totalPages.value) loadPage(page.value + 1); }
    function gotoInput(v) { const n = parseInt(v, 10); if (!isNaN(n)) loadPage(n); }
    function setPageSize(n) { pageSize.value = n; loadPage(1); }
    async function ensureOpen() {
      if (!open.value) { open.value = true; if (rows.value.length === 0 && total.value > 0) await loadPage(1); }
      else { open.value = false; }
    }
    // 展开本页 ↔ 收起本页（仅作用于当前页已加载记录）
    function toggleExpand() {
      if (allOpen.value) { allOpen.value = false; collapseNonce.value++; return; }
      allOpen.value = true;
    }
    async function doSearch() { await reload(); }
    async function clearSearch() { q.value = ""; await reload(); }
    async function applyNoteFilter(f) { if (noteFilter.value === f) return; noteFilter.value = f; await reload(); }

    // 全局搜索框驱动：父级 bump extQueryNonce → 同步本区 q 并重检索
    watch(() => props.extQueryNonce, () => {
      q.value = (props.extQuery || "").trim();
      reload();
    });
    // note 变更后（保存/批量），若正按 note 过滤则重载以反映成员变化
    watch(() => props.notesNonce, () => { if (noteFilter.value) reload(); });

    if (props.openByDefault && props.total > 0) loadPage(1);

    const noteOf = (key) => ((props.notes && props.notes[key]) ? props.notes[key].note : "");
    function onSaveNote(payload) { emit("save-note", { ...payload, zone: props.zone }); }

    return { open, rows, loading, allOpen, collapseNonce, ensureOpen, toggleExpand,
             page, pageSize, totalPages, loadPage, prevPage, nextPage, gotoInput, setPageSize,
             q, active, noteFilter, total, fullTotal, doSearch, clearSearch, applyNoteFilter,
             hasNoteCount, noNoteCount, noteOf, onSaveNote };
  },
  template: `
  <div class="zone" :class="zone">
    <div class="zone-head" @click="ensureOpen">
      <span class="bar"></span>
      <span>{{ label }}</span>
      <span class="count">{{ rows.length }} / {{ total }}{{ active ? ' (筛选)' : '' }}</span>
      <div class="actions" @click.stop>
        <button class="mini-btn" @click="toggleExpand">{{ allOpen ? '收起本页' : '展开本页' }}</button>
        <a v-for="x in (extraExports || [])" :key="x.url" class="mini-btn" :href="x.url"
           :title="x.title || x.label">{{ x.label }}</a>
        <a v-if="exportUrl" class="mini-btn" :href="exportUrl">{{ exportLabel || '导出 Excel' }}</a>
      </div>
    </div>
    <!-- 分区工具行：搜索 / 评议筛选 / 分页 / 页大小（独立于分区头，不再拥挤） -->
    <div class="zone-toolbar" v-if="open" @click.stop>
      <input class="zone-search" v-model="q" @keyup.enter="doSearch" placeholder="按键值搜索" />
      <button class="mini-btn" @click="doSearch">搜索</button>
      <button class="mini-btn" v-if="q.trim()" @click="clearSearch">清除</button>
      <template v-if="supportsNote">
        <button :class="['mini-btn', noteFilter==='' ? 'active' : '']" @click="applyNoteFilter('')">全部 {{ fullTotal }}</button>
        <button :class="['mini-btn', noteFilter==='has' ? 'active' : '']" @click="applyNoteFilter('has')">📝 已评议 {{ hasNoteCount }}</button>
        <button :class="['mini-btn', noteFilter==='none' ? 'active' : '']" @click="applyNoteFilter('none')">未评议 {{ noNoteCount }}</button>
      </template>
      <span class="zt-spacer"></span>
      <span class="zone-pager" v-if="totalPages > 1">
        <button class="mini-btn" :disabled="page<=1" @click="prevPage">‹ 上一页</button>
        第 <input class="pager-input" :value="page" @keyup.enter="gotoInput($event.target.value)" /> / {{ totalPages }} 页
        <button class="mini-btn" :disabled="page>=totalPages" @click="nextPage">下一页 ›</button>
      </span>
      <select class="pager-size" :value="pageSize" @change="setPageSize(+$event.target.value)">
        <option :value="10">10/页</option>
        <option :value="50">50/页</option>
      </select>
    </div>
    <div class="zone-body" v-if="open">
      <div class="empty" v-if="total === 0">{{ active ? '无匹配记录' : '无记录' }}</div>
      <RecordRow v-for="(r, idx) in rows" :key="idx" :row="r" :skip-set="skipSet" :column-names="columnNames"
                 :source-a="sourceA" :source-b="sourceB" :force-open="allOpen" :force-collapse="collapseNonce"
                 :default-open="recordsOpen" :supports-note="supportsNote" :note="noteOf(r.key)" :dyn-cols="dynCols"
                 :monitor-map="monitorMap" :cond-tips="condTips" :join="join" @save-note="onSaveNote" />
      <div class="load-more" v-if="loading">
        <span class="muted">加载中…</span>
      </div>
    </div>
  </div>`,
};

/* ---------- 列表分页（lazy load）：大列表按页切片渲染，避免超多条目一次铺满 DOM ---------- */
function usePager(listGetter, defaultSize) {
  const page = ref(1);
  const size = ref(defaultSize);
  const total = computed(() => listGetter().length);
  const pages = computed(() => Math.max(1, Math.ceil(total.value / size.value)));
  const paged = computed(() => listGetter().slice((page.value - 1) * size.value, page.value * size.value));
  function go(n) { page.value = Math.min(Math.max(1, (n | 0) || 1), pages.value); }
  function resize(s) { size.value = s; page.value = 1; }
  function reset() { page.value = 1; }
  // reactive 包装：嵌套 ref 在模板中自动解包（pg.paged 直接是数组、pg.page 是数值）
  return reactive({ page, size, total, pages, paged, go, resize, reset });
}
/* 分页控件（列表卡片头部；复用 zone-pager 样式） */
const ListPager = {
  props: { page: Number, pages: Number, total: Number, size: Number },
  emits: ["go", "resize"],
  template: `
  <span class="zone-pager" @click.stop>
    <button class="mini-btn" :disabled="page<=1" @click="$emit('go', page-1)">‹ 上一页</button>
    <span>第 <input class="pager-input" :value="page"
        @keyup.enter="$emit('go', parseInt($event.target.value) || 1)" /> / {{ pages }} 页 · 共 {{ total }} 条</span>
    <button class="mini-btn" :disabled="page>=pages" @click="$emit('go', page+1)">下一页 ›</button>
    <select class="pager-size" :value="size" @change="$emit('resize', +$event.target.value)" title="每页条数">
      <option :value="50">50/页</option>
      <option :value="100">100/页</option>
      <option :value="200">200/页</option>
    </select>
  </span>`,
};

/* ---------- 长文本提示折叠（批次概览等提示行：>500 字仅展示前 500，点击展开/收起） ---------- */
const FOLD_LIMIT = 500;
const FoldHint = {
  props: { text: { type: String, default: "" } },
  setup(props) {
    const open = ref(false);
    const long = computed(() => (props.text || "").length > FOLD_LIMIT);
    const shown = computed(() =>
      open.value || !long.value ? (props.text || "") : (props.text || "").slice(0, FOLD_LIMIT) + "…");
    function toggle() { open.value = !open.value; }
    return { open, long, shown, toggle };
  },
  template: `
  <span class="fold-hint"><span class="fold-text">{{ shown }}</span><button
    v-if="long" class="mini-btn fold-toggle" @click="toggle">{{ open ? '收起' : '展开' }}</button></span>`,
};

/* ---------- 关注字段监测（DISCARD_COLS）表 + 卡片 + 批次情况总结页 ---------- */
/* 监测取值表：批次卡片 / 单文件结果卡片 / 批次总结页共用（自带 100/页分页）。 */
const DiscardTable = {
  props: { rows: { type: Array, default: () => [] }, srcA: { type: String, default: "A" }, srcB: { type: String, default: "B" } },
  setup(props) {
    const pg = usePager(() => props.rows || [], 100);
    function vals(r, side) {
      const src = side === "a" ? props.srcA : props.srcB;
      if (r.field_type === 3) return "（不监控：无法对比，仅报表展示）";
      if (r.file_missing) return "（" + src + " 原文不可采集" + (r.error ? "：" + r.error : "") + "）";
      const list = side === "a" ? r.values_a : r.values_b;
      let s = !list || !list.length ? "（无数据行）" : list.map(v => !v ? "（空）" : v).join("、");
      if (side === "a" ? r.truncated_a : r.truncated_b) s += "…（超出上限已截断）";
      return s;
    }
    // 判定结果按字段类型：1 废弃字段 / 4 数据治理 = 新线取值应为旧线子集；2 功能未实施 = 新旧线应完全一致；3 无法对比 = 不监控
    function matchText(r) {
      if (r.field_type === 3) return "不监控";
      if (r.matched === true) return r.field_type === 2 ? "新旧线一致" : "新线输出正常";
      if (r.matched === false) return r.field_type === 2 ? "新旧线不一致" : "新线不为旧线子集";
      return "—";
    }
    function matchCls(r) {
      if (r.matched === true && r.field_type !== 3) return "ok";
      if (r.matched === false && r.field_type !== 3) return "severe";
      return "";
    }
    function typeTip(r) {
      const t = r.field_type;
      if (t === 1) return "废弃字段：新线取值应为旧线子集，超出即提示（出报表）";
      if (t === 2) return "功能未实施：新旧线取值应完全一致，不一致即提示（出报表）";
      if (t === 3) return "无法对比：时间戳/内部序号类栏位，仅报表展示，不监控不列具体值";
      if (t === 4) return "数据治理：新线取值应为旧线子集，超出即提示（出报表）";
      return "未指定类型：按子集要求判定（新线取值应为旧线子集）";
    }
    function matchTip(r) {
      if (r.field_type === 3) return "无法对比栏位不参与监控";
      if (r.matched === true) return props.srcB + " 侧取值符合该字段类型要求";
      if (r.matched === false) return props.srcB + " 侧取值不符合该字段类型要求，需人工核查";
      return "原文不可采集，无法判定";
    }
    return { pg, vals, matchText, matchCls, typeTip, matchTip };
  },
  template: `
  <div style="overflow-x:auto;">
    <table class="discard-table" v-if="rows.length">
      <thead><tr>
        <th>昵称</th><th>归属组</th><th>实际文件名</th><th>字段序号</th><th>字段名</th><th>字段含义</th><th>字段类型</th>
        <th>{{ srcA }} 的所有取值</th><th>{{ srcB }} 的所有取值</th><th>判定结果</th>
      </tr></thead>
      <tbody>
        <tr v-for="(r, i) in pg.paged" :key="i">
          <td>{{ r.nickname }}</td>
          <td>{{ r.group }}</td>
          <td class="mono">{{ r.file_name }}</td>
          <td>{{ r.col_seq }}</td>
          <td>{{ r.field_name }}</td>
          <td>{{ r.field_meaning }}</td>
          <td><span class="group-badge" :title="typeTip(r)">{{ r.type_label || '未指定' }}</span></td>
          <td class="vals" :class="{ bad: r.file_missing && r.field_type !== 3 }">{{ vals(r, 'a') }}</td>
          <td class="vals" :class="{ bad: r.file_missing && r.field_type !== 3 }">{{ vals(r, 'b') }}</td>
          <td><span class="badge-grade" :class="matchCls(r)"
                    :title="matchTip(r)">{{ matchText(r) }}</span></td>
        </tr>
      </tbody>
    </table>
    <div class="empty" v-if="!rows.length">无监测数据行</div>
    <div v-if="rows.length" style="margin-top:8px; display:flex; justify-content:flex-end;">
      <ListPager :page="pg.page" :pages="pg.pages" :total="pg.total" :size="pg.size"
                 @go="pg.go" @resize="pg.resize" />
    </div>
  </div>`,
};

/* 关注字段监测卡片：batchId（批次详情）/ jobId（单文件·报表结果页）二选一；未命中不渲染。 */
const DiscardCard = {
  props: { batchId: String, jobId: String },
  setup(props) {
    const data = ref(null); const err = ref(""); let timer = null; let stopped = false;
    async function load() {
      if (stopped) return;
      try {
        const url = props.batchId ? "/api/batches/" + props.batchId + "/discard-cols"
                                  : "/api/jobs/" + props.jobId + "/discard-cols";
        data.value = await api(url);
        err.value = "";
        if (data.value && data.value.status === "pending" && !stopped) timer = setTimeout(load, 2500);
      } catch (e) { err.value = e.message; }
    }
    onMounted(load);
    onBeforeUnmount(() => { stopped = true; if (timer) clearTimeout(timer); });
    const show = computed(() => data.value && (data.value.hit || data.value.status === "pending"));
    const srcA2 = computed(() => (data.value && data.value.src_a) || "A");
    const srcB2 = computed(() => (data.value && data.value.src_b) || "B");
    const waiting = computed(() => data.value && !((data.value.rows || []).length)
      && (data.value.status === "pending" || data.value.status === "running"));
    const csvHref = computed(() => props.batchId ? "/api/batches/" + props.batchId + "/discard-cols.csv" : "");
    return { data, err, show, srcA2, srcB2, waiting, csvHref, fmtTime };
  },
  template: `
  <div class="card" v-if="show">
    <div class="card-head">🔍 关注字段监测（DISCARD_COLS）
      <div class="head-actions">
        <span v-if="data.generated_at" class="count" style="align-self:center;">采集于 {{ fmtTime(data.generated_at) }}</span>
        <a v-if="batchId && data.hit" class="mini-btn" :href="csvHref"
           :title="'下载本批次关注字段 ' + (d.src_a || 'A') + '/' + (d.src_b || 'B') + ' 取值范围 CSV（UTF-8 BOM，可直接用 Excel 打开）'">⬇ DISCARD_COLS.csv</a>
      </div>
    </div>
    <div class="card-body">
      <div v-if="waiting" class="empty">⏳ 对比仍在执行中，完成后自动采集监测栏位取值。</div>
      <template v-else>
        <DiscardTable :rows="data.rows || []" :src-a="srcA2" :src-b="srcB2" />
        <p class="hint" style="margin:8px 0 0;">取值按首次出现顺序去重（每侧上限 1000 个）；（空）= 栏位存在但值为空。这些栏位新旧线理论上取值范围固定且两侧一致，不一致需人工核查。</p>
      </template>
      <div v-if="err" class="error-box">{{ err }}</div>
    </div>
  </div>`,
};

/* 批次情况总结页：概览 + 全部文本偏离度双指标（内容/条数）+ 关注字段监测表；
   各分区按表名/归属组搜索；可下载自包含 HTML 与一分区一 Sheet 的 Excel。 */
const BatchSummaryPage = {
  components: { ListPager },
  emits: ["back"],
  props: { batchId: String, backText: { type: String, default: "返回" } },
  setup(props, { emit }) {
    const p = ref(null); const err = ref(""); const busy = ref(false);
    async function load() {
      busy.value = true;
      try { p.value = await api("/api/batches/" + props.batchId + "/summary-report"); err.value = ""; }
      catch (e) { err.value = e.message; }
      finally { busy.value = false; }
    }
    onMounted(load);
    const htmlHref = computed(() => "/api/batches/" + props.batchId + "/summary-report.html");
    const xlsxHref = computed(() => "/api/batches/" + props.batchId + "/summary-report.xlsx");
    const STATUS_TEXT = { done: "已完成", running: "执行中", preparing: "准备中", error: "异常" };
    const d = computed(() => (p.value && p.value.discard) || {});
    // 偏离度双指标徽标：微量偏移（紫）/ 务必关注（黄）/ 严重问题（红）/ 差异兜底（淡黄）/ 正常（绿）
    const GRADE_CLS = { "微量偏移": "purple", "务必关注": "yellow", "严重问题": "severe", "差异": "fallback", "正常": "ok" };
    function gradeCls(g) { return GRADE_CLS[g] || "ok"; }
    function pct(v) { return (v * 100).toFixed(1); }
    // 分区搜索（表名 + 归属组 + 类型，AND 组合；类型为下拉选本批次出现的取值，需求②）
    const devNick = ref(""); const devGroup = ref(""); const devType = ref("");
    const discNick = ref(""); const discGroup = ref("");
    const devTypes = computed(() => {
      const set = new Set();
      (p.value ? (p.value.deviations || []) : []).forEach(r => { if (r.parm_type) set.add(r.parm_type); });
      return [...set].sort();
    });
    function hits(list, nick, group, type) {
      const n = nick.value.trim().toLowerCase(); const g = group.value.trim().toLowerCase();
      const t = type ? type.value : "";
      if (!n && !g && !t) return list;
      return list.filter(r => {
        const rn = (r.nickname || "").toLowerCase(); const rg = (r.group || "").toLowerCase();
        return (!n || rn.indexOf(n) >= 0) && (!g || rg.indexOf(g) >= 0)
            && (!t || (r.parm_type || "") === t);
      });
    }
    const devs = computed(() => hits(p.value ? (p.value.deviations || []) : [], devNick, devGroup, devType));
    const discRows = computed(() => hits(d.value.rows || [], discNick, discGroup, null));
    const devPg = usePager(() => devs.value, 50);
    const discPg = usePager(() => discRows.value, 100);
    watch([devNick, devGroup, devType], () => devPg.reset());
    watch([discNick, discGroup], () => discPg.reset());
    return { p, err, busy, load, htmlHref, xlsxHref, STATUS_TEXT, d,
             gradeCls, pct, devNick, devGroup, devType, devTypes, discNick, discGroup,
             devs, discRows, devPg, discPg,
             fmtTime, goBack: () => emit("back") };
  },
  template: `
  <div>
    <PageHeader :back-text="backText" @back="goBack" title="批次情况总结">
      <template #meta>
        <span class="jid" v-if="p">{{ p.batch_id }}</span>
        <span class="group-badge" v-if="p && p.label">🏷 {{ p.label }}</span>
        <span class="badge-status" v-if="p" :class="p.status">{{ STATUS_TEXT[p.status] || p.status }}</span>
      </template>
      <template #actions>
        <button class="mini-btn" @click="load" :disabled="busy">↻ 刷新</button>
        <a class="mini-btn" v-if="p" :href="xlsxHref"
           title="下载批次总结 Excel：概览 / 偏离度（全部文本双指标）/ 关注字段监测，一个分区一个 Sheet">⬇ 下载 Excel</a>
        <a class="mini-btn" v-if="p" :href="htmlHref"
           title="下载自包含 HTML 报告（全量内容 + 分区搜索，可离线打开归档）">⬇ 下载 HTML</a>
      </template>
    </PageHeader>
    <div class="loading" v-if="!p && !err">加载中…</div>
    <div class="error-box" v-if="err">{{ err }}</div>
    <template v-if="p">
      <div class="card">
        <div class="card-head">📦 批次概览</div>
        <div class="card-body">
          <div class="summary-metrics">
            <div class="metric total"><div class="num">{{ p.total_files }}</div><div class="lbl">文本总数</div></div>
            <div class="metric diff"><div class="num">{{ p.diff_files }}</div><div class="lbl">存在差异</div></div>
            <div class="metric"><div class="num">{{ p.done }}</div><div class="lbl">已完成</div></div>
            <div class="metric" :class="{ diff: p.failed > 0 }"><div class="num">{{ p.failed }}</div><div class="lbl">失败</div></div>
            <div class="metric only"><div class="num">{{ p.no_rule_count }}</div><div class="lbl">无规则未对比</div></div>
            <div class="metric only"><div class="num">{{ p.missing_count }}</div><div class="lbl">缺失文件</div></div>
          </div>
          <div style="margin-top:12px;font-size:12px;color:var(--text-soft);">
            {{ p.src_a }}：{{ p.dir_a }}<br/>{{ p.src_b }}：{{ p.dir_b }}<br/>
            对比范围：{{ p.group_name ? '分组「' + p.group_name + '」（仅分组成员命中的文本）' : '全部文本（未选分组）' }}<br/>
            开始 {{ fmtTime(p.started_at) }} · 完成 {{ fmtTime(p.finished_at) }} · 报告生成于 {{ fmtTime(p.generated_at) }}
          </div>
        </div>
      </div>
      <div class="card">
        <div class="card-head">📉 文本偏离度（全部文本 · 双指标）
          <div class="head-actions"><ListPager :page="devPg.page" :pages="devPg.pages" :total="devPg.total"
                    :size="devPg.size" @go="devPg.go" @resize="devPg.resize" /></div>
        </div>
        <div class="card-body">
          <div class="sec-search">
            <label>表名 <input v-model="devNick" placeholder="按表名（昵称）搜索" /></label>
            <label>归属组 <input v-model="devGroup" placeholder="按归属组搜索" /></label>
            <label>类型 <select v-model="devType" style="min-width:110px;">
              <option value="">全部</option>
              <option v-for="t in devTypes" :key="t" :value="t">{{ t }}</option>
            </select></label>
            <span class="hint" v-if="devs.length !== (p.deviations || []).length">命中 {{ devs.length }} / {{ (p.deviations || []).length }}</span>
          </div>
          <div class="empty" v-if="!devs.length">无已完成文本（或全部完全匹配无差异行）。</div>
          <div v-else style="overflow-x:auto;">
            <table class="discard-table">
              <thead><tr><th>#</th><th>表名（昵称）</th><th>归属组</th><th>类型</th><th>文件名</th>
                <th style="min-width:150px;">内容偏离度</th><th style="min-width:150px;">条数偏离度</th>
                <th>完全匹配</th><th>有差异</th><th>仅{{ p.src_a }}</th><th>仅{{ p.src_b }}</th></tr></thead>
              <tbody>
                <tr v-for="(t, i) in devPg.paged" :key="i">
                  <td>{{ (devPg.page - 1) * devPg.size + i + 1 }}</td>
                  <td>{{ t.nickname }}</td>
                  <td>{{ t.group }}</td>
                  <td class="mono">{{ t.parm_type || '—' }}</td>
                  <td class="mono">{{ t.file_name }}</td>
                  <td>
                    <template v-if="t.content_ratio !== null && t.content_ratio !== undefined">
                      <span class="conc-bar" style="width:90px;"><span :style="{ width: Math.min(100, pct(t.content_ratio)) + '%' }"></span></span>
                      <b style="margin-left:6px;">{{ pct(t.content_ratio) }}%</b>
                      <span class="badge-grade" :class="gradeCls(t.content_grade)">{{ t.content_grade }}</span>
                    </template>
                    <template v-else>— <span v-if="t.content_grade === '差异'" class="badge-grade fallback">差异</span></template>
                  </td>
                  <td>
                    <span class="conc-bar count-bar" style="width:90px;"><span :style="{ width: Math.min(100, pct(t.count_ratio)) + '%' }"></span></span>
                    <b style="margin-left:6px;">{{ pct(t.count_ratio) }}%</b>
                    <span class="badge-grade" :class="gradeCls(t.count_grade)">{{ t.count_grade }}</span>
                  </td>
                  <td>{{ t.equal }}</td><td><b style="color:var(--diff-bar)">{{ t.diff }}</b></td>
                  <td>{{ t.only_a }}</td><td>{{ t.only_b }}</td>
                </tr>
              </tbody>
            </table>
            <p class="hint" style="margin:8px 0 0;">内容偏离度 = 有差异条数 / 已匹配键值的记录数（完全匹配+有差异，不含仅{{ p.src_a }}/仅{{ p.src_b }}；无已匹配记录显示—）；条数偏离度 = |{{ p.src_b }} − {{ p.src_a }}|总条数差 / {{ p.src_a }}选区总条数。分级（两指标同）：≥10% 微量偏移（紫）、≥20% 务必关注（黄）、≥50% 严重问题（红）。</p>
          </div>
        </div>
      </div>
      <div class="card">
        <div class="card-head">🔍 关注字段取值监测（DISCARD_COLS）
          <div class="head-actions" v-if="d.hit">
            <a class="mini-btn" :href="'/api/batches/' + p.batch_id + '/discard-cols.csv'"
               :title="'下载本批次关注字段 ' + p.src_a + '/' + p.src_b + ' 取值范围 CSV'">⬇ DISCARD_COLS.csv</a>
          </div>
        </div>
        <div class="card-body">
          <div class="empty" v-if="!d.hit">{{ d.status === 'pending' ? '⏳ 批次仍在执行中，完成后自动采集。' : '本批次无可监测命中文本（未在「设置」导入 DISCARD 监测配置，或昵称未命中）。' }}</div>
          <template v-else>
            <div class="sec-search">
              <label>表名 <input v-model="discNick" placeholder="按表名（昵称）搜索" /></label>
              <label>归属组 <input v-model="discGroup" placeholder="按归属组搜索" /></label>
              <span class="hint" v-if="discRows.length !== (d.rows || []).length">命中 {{ discRows.length }} / {{ (d.rows || []).length }}</span>
            </div>
            <DiscardTable :rows="discRows" :src-a="d.src_a || p.src_a" :src-b="d.src_b || p.src_b" />
            <p class="hint" style="margin:8px 0 0;">取值按首次出现顺序去重（每侧上限 1000 个）；（空）= 栏位存在但值为空。两侧取值范围理论上应一致，不一致需人工核查。</p>
          </template>
        </div>
      </div>
    </template>
  </div>`,
};

/* ---------- 配置展览区（只读 + 编辑重跑） ---------- */
const ConfigPanel = {
  components: { SeqField },
  props: ["meta", "encodings"],
  emits: ["rerun"],
  setup(props, { emit }) {
    const editing = ref(false);
    const busy = ref(false);
    const err = ref("");
    const form = reactive({
      nickname: "", file_glob: "*", delimiter: " | ", trailer_prefix: "|||||",
      encoding_a: "auto", encoding_b: "auto",
      source_a: "A", source_b: "B",
      key_seq: "", omit_seq: "", pri_seq: "", replace_rules_text: "",
      cond_groups: [],
      trim_space: false, join_enabled: false,
      join_key_seq: "", join_target_key_seq: "", join_fetch_seq: "", join_file_pattern: "",
      join_dir_a: "", join_dir_b: "", join_label: "", join_delimiter: "", join_encoding: "",
      join_trailer_prefix: "",
    });
    const columnNames = ref((props.meta.config || {}).column_names || []);
    function applyJoinEcho(c) {
      form.trim_space = !!(c && c.trim_space);
      const en = !!(c && c.join_enabled);
      form.join_enabled = en;
      fillJoinForm(form, STD_JOIN_FIELDS, en ? c : null, en);
    }

    function rrToText(rr) {
      const disp = {};
      Object.keys(rr || {}).forEach(k => { disp[String(Number(k) + 1)] = rr[k]; });
      return Object.keys(disp).length ? JSON.stringify(disp) : "";
    }

    function loadFromMeta() {
      const c = props.meta.config || {};
      form.nickname = c.nickname || "";
      form.file_glob = c.file_glob || "*";
      form.delimiter = c.delimiter != null ? c.delimiter : " | ";
      form.trailer_prefix = c.trailer_prefix || "|||||";
      form.encoding_a = c.encoding_a || "auto";
      form.encoding_b = c.encoding_b || "auto";
      form.source_a = c.source_a || "A";
      form.source_b = c.source_b || "B";
      form.key_seq = seqToStr(c.key_columns);
      form.omit_seq = seqToStr(c.omit_columns);
      form.pri_seq = c.pri_seq || "";
      form.addmod = c.addmod || "";
      form.replace_rules_text = rrToText(c.replace_rules);
      form.cond_groups = condDefsToGroups(c.cond_defs);
      applyJoinEcho(c);
      columnNames.value = c.column_names || [];
    }
    loadFromMeta();
    watch(() => props.meta, loadFromMeta);

    function startEdit() { editing.value = true; loadConfFiles(); resolveTarget(); }
    function cancel() { editing.value = false; err.value = ""; loadFromMeta(); }

    const toast = ref("");
    // 需求⑤：保存目标配置文件——默认该作业创建时记录的来源文件（conf_file；内联/旧记录回退 current.conf），
    // 编辑时可在全部配置文件间切换；保存只写目标文件，不影响其他文件（Q14 口径）
    const confTarget = ref("");
    const confFiles = ref([]);
    async function loadConfFiles() {
      try {
        const r = await api("/api/config-files");
        confFiles.value = (r.files || []).map(f => typeof f === "string" ? { name: f } : f);
        // 存量迁移兜底：conf_file 指向已合并进 current.conf 的旧单文件时回退 current.conf，
        // 防止保存时按旧文件名复活单文件（split 条目重新散落）
        if (confTarget.value && confFiles.value.length
            && !confFiles.value.some(f => f.name === confTarget.value)) {
          confTarget.value = "current.conf";
        }
      } catch (e) { confFiles.value = []; }
    }
    function resolveTarget() {
      const cf = (props.meta || {}).conf_file;
      if (!confTarget.value) {
        confTarget.value = cf && cf !== "内联" ? cf : "current.conf";
      }
      return confTarget.value;
    }

    function buildBody() {
      const body = {
        nickname: form.nickname || null, file_glob: form.file_glob || null,
        delimiter: form.delimiter,
        trailer_prefix: form.trailer_prefix,
        encoding_a: form.encoding_a, encoding_b: form.encoding_b,
        source_a: form.source_a || null, source_b: form.source_b || null,
        key_seq: form.key_seq || null, omit_seq: form.omit_seq || null,
        pri_seq: form.pri_seq || null,
        addmod: form.addmod || null,
        // 需求⑤：持久化目标 = 该作业所用配置文件（可下拉改选）；后端只写该文件，互不影响
        target: resolveTarget(),
        // 透传列名，确保重跑结果与正常发起一致地显示列名（保存时同步重编码 COLS）
        column_names: columnNames.value && columnNames.value.length ? columnNames.value : null,
        // 条件对比组（显式携带；重跑/保存均保留；仅下发含有效子规则的组，rules 数组新形状）
        cond_groups: groupsToPayload(form.cond_groups),
        // 文本连接对比（始终携带 10 个 join_* 键：未启用时全空串 → 服务端清除关联）与去空格开关
        ...joinBodyFields(form, STD_JOIN_FIELDS, form.join_enabled),
        trim_space: !!form.trim_space,
      };
      if (form.replace_rules_text.trim()) {
        try { body.replace_rules = JSON.parse(form.replace_rules_text); }
        catch (e) { throw new Error("替换规则 JSON 解析失败: " + e.message); }
      }
      return body;
    }

    async function rerun() {
      err.value = ""; busy.value = true;
      try {
        // 就地重跑：覆盖原作业结果并持久化（沿用 job_id，可重入查看；批次结果同步刷新）
        const r = await jpost(`/api/jobs/${props.meta.job_id}/rerun`, buildBody());
        editing.value = false;
        emit("rerun", r.job_id);
      } catch (e) { err.value = e.message; }
      finally { busy.value = false; }
    }

    // 需求⑤：修改配置后重跑本批次「同昵称」全部文本（以本作业为基准，本作业包含在内）
    async function rerunNicknames() {
      err.value = ""; busy.value = true;
      try {
        if (!form.nickname) throw new Error("需填写昵称才能重跑同昵称");
        const ok = await askConfirm("确认以当前修改后的配置重跑本批次所有「"
            + (form.nickname || (props.meta.config || {}).nickname) + "」昵称的文本对比任务？"
            + "各作业旧结果将被清空并重新对比。", { okText: "重跑" });
        if (!ok) return;
        const r = await jpost(`/api/jobs/${props.meta.job_id}/rerun-nicknames`, buildBody());
        editing.value = false;
        notify("已重跑同昵称 " + (r.count || 0) + " 个作业"
            + ((r.skipped_running || []).length ? "（" + r.skipped_running.length + " 个进行中的作业已跳过）" : ""), "ok");
        emit("rerun", props.meta.job_id); // 本作业就地刷新
      } catch (e) { err.value = e.message; }
      finally { busy.value = false; }
    }

    // 点 4：同步最新的对比配置（按昵称从配置库取生效合并版本，填入表单，便于直接重跑）
    async function syncLatest() {
      err.value = ""; busy.value = true;
      try {
        const nick = form.nickname || (props.meta.config || {}).nickname;
        if (!nick) throw new Error("当前配置无昵称，无法同步最新配置");
        const c = await api("/api/configs/get?nickname=" + encodeURIComponent(nick));
        form.nickname = c.nickname || form.nickname;
        if (c.delimiter != null) form.delimiter = c.delimiter;
        if (c.trailer_prefix) form.trailer_prefix = c.trailer_prefix;
        if (c.encoding_a) form.encoding_a = c.encoding_a;
        if (c.encoding_b) form.encoding_b = c.encoding_b;
        if (c.source_a) form.source_a = c.source_a;
        if (c.source_b) form.source_b = c.source_b;
        form.key_seq = seqToStr(c.key_columns);
        form.omit_seq = seqToStr(c.omit_columns);
        form.replace_rules_text = rrToText(c.replace_rules);
        form.cond_groups = condDefsToGroups(c.cond_defs);
        applyJoinEcho(c);
        columnNames.value = c.column_names || columnNames.value;
        editing.value = true;
        toast.value = "已同步最新配置（来源 " + (c._source || "配置库") + "），确认后点「修改并重新执行」";
        setTimeout(() => toast.value = "", 3500);
      } catch (e) { err.value = e.message; }
      finally { busy.value = false; }
    }

    // 需求⑤：将结果页修改的规则持久化到该作业实际使用的配置文件（target 默认 conf_file，可下拉改选），
    // 目标文件内同（昵称+通配名）替换、其他文件不动
    async function saveConfig() {
      err.value = ""; busy.value = true;
      try {
        if (!form.nickname) throw new Error("需填写昵称才能保存到配置");
        const r = await jpost("/api/configs", buildBody());
        const target = r.target || (r.files || []).join("、");
        const msg = "配置已保存到 " + target
            + (r.replaced_line ? "（覆盖第 " + r.replaced_line + " 行）" : "（新增规则）");
        notify(msg, "ok");
        toast.value = msg;
        setTimeout(() => toast.value = "", 2500);
      } catch (e) { err.value = e.message; notify("保存失败: " + e.message, "error"); }
      finally { busy.value = false; }
    }

    // 条件对比组编辑（组级增删/上下移 + 组内子规则增删/上下移；顺序 = 路由优先级）
    function addCondGroup() { form.cond_groups.push({ name: "", rules: [newSubRule()] }); }
    function delCondGroup(i) { form.cond_groups.splice(i, 1); }
    function moveCondGroup(i, d) {
      const j = i + d;
      if (j < 0 || j >= form.cond_groups.length) return;
      [form.cond_groups[i], form.cond_groups[j]] = [form.cond_groups[j], form.cond_groups[i]];
    }
    function addSub(g) { g.rules.push(newSubRule()); }
    function delSub(g, i) { if (g.rules.length > 1) g.rules.splice(i, 1); }
    function moveSub(g, i, d) {
      const j = i + d;
      if (j < 0 || j >= g.rules.length) return;
      [g.rules[i], g.rules[j]] = [g.rules[j], g.rules[i]];
    }

    return { editing, busy, err, form, columnNames, toast, confTarget, confFiles, cfgLock,
             addCondGroup, delCondGroup, moveCondGroup, addSub, delSub, moveSub,
             startEdit, cancel, rerun, rerunNicknames, saveConfig, syncLatest };
  },
  template: `
  <div class="card">
    <div class="card-head">⚙️ 本次对比配置
      <span class="group-badge" v-if="(meta.config||{}).group">归属组 {{ meta.config.group }}</span>
      <span class="group-badge conf-src" v-if="meta.conf_file" :title="'本作业创建时使用的配置文件'">🗂 {{ meta.conf_file === '内联' ? '配置来源：提交内联' : '配置来源：' + meta.conf_file }}</span>
      <div class="head-actions">
        <button class="mini-btn" @click="syncLatest" :disabled="busy" title="按昵称从配置库拉取最新生效配置填入">↻ 同步最新配置</button>
        <button v-if="!editing" class="mini-btn" @click="startEdit">编辑</button>
        <button v-if="editing" class="mini-btn" @click="cancel">取消</button>
        <button v-if="editing" class="mini-btn" @click="saveConfig" :disabled="busy || cfgLock.locked"
                :title="cfgLock.locked ? '配置已锁闭：保存不可用（修改仅驻留本页，「修改并重新执行 / 重跑同昵称」仍可用）' : '持久化到该作业来源配置文件（锁闭期间仅驻留本页）'">保存到配置</button>
        <button v-if="editing" class="mini-btn" @click="rerunNicknames" :disabled="busy"
                title="以当前修改后的配置重跑本批次所有同昵称文本（普通文本对比则重跑批次下全部文本任务）">↻ 重跑同昵称</button>
        <button v-if="editing" class="btn sm" @click="rerun" :disabled="busy">
          {{ busy ? '提交中…' : '修改并重新执行' }}
        </button>
      </div>
    </div>
    <div class="card-body">
      <div class="cfg-files">{{ form.source_a || 'A' }}: <code>{{ meta.file_a }}</code> &nbsp;↔&nbsp; {{ form.source_b || 'B' }}: <code>{{ meta.file_b }}</code></div>
      <div class="form-grid" style="margin-top:12px;">
        <div class="field"><label>昵称</label>
          <input v-model="form.nickname" :readonly="!editing" /></div>
        <div class="field mono"><label>文件通配名</label>
          <input v-model="form.file_glob" :readonly="!editing" placeholder="如 01A***0*.v01" /></div>
        <div class="field mono"><label>分隔符</label>
          <input v-model="form.delimiter" :readonly="!editing" /></div>
        <SeqField label="主键序列 KEYSEQ" v-model="form.key_seq" :column-names="columnNames" :readonly="!editing" />
        <SeqField label="跳过序列 OMITSEQ" v-model="form.omit_seq" :column-names="columnNames" :readonly="!editing" />
        <div class="field"><label>A 编码</label>
          <select v-model="form.encoding_a" :disabled="!editing">
            <option v-for="e in encodings" :key="e" :value="e">{{ e }}</option></select></div>
        <div class="field"><label>B 编码</label>
          <select v-model="form.encoding_b" :disabled="!editing">
            <option v-for="e in encodings" :key="e" :value="e">{{ e }}</option></select></div>
        <div class="field"><label>A 来源名称</label>
          <input v-model="form.source_a" :readonly="!editing" /></div>
        <div class="field"><label>B 来源名称</label>
          <input v-model="form.source_b" :readonly="!editing" /></div>
        <div class="field mono"><label>尾部前缀</label>
          <input v-model="form.trailer_prefix" :readonly="!editing" /></div>
        <div class="field"><label>对比优先级 PRISEQ（1 最高）</label>
          <select v-model="form.pri_seq" :disabled="!editing">
            <option value="">默认（5）</option>
            <option v-for="n in [1,2,3,4,5]" :key="n" :value="String(n)">{{ n }}</option>
          </select></div>
        <div class="field mono"><label>增量过滤 ADDMOD（1-based 栏位，逗号分隔）</label>
          <input v-model="form.addmod" :readonly="!editing" placeholder="如 2,5；留空 = 全量对比" /></div>
        <div class="field" v-if="editing"><label>保存目标配置文件（只写所选文件，其他文件不受影响）</label>
          <select v-model="confTarget" class="sel">
            <option v-for="f in confFiles" :key="f.name" :value="f.name"
                    :disabled="f.name === 'default.conf'">{{ f.name }}（{{ f.rules || 0 }} 条规则）</option>
          </select></div>
      </div>
      <div class="join-form-box" style="margin-top:12px;">
        <div class="jfb-head" style="margin-bottom:6px;">
          <label style="display:inline-flex;align-items:center;gap:6px;font-weight:400;">
            <input type="checkbox" v-model="form.trim_space" :disabled="!editing" />去空格前处理
          </label>
          <span class="hint">默认关；开启后比对与建键前去除各栏位首尾空格（含全/半角空格），页面与导出仍展示原始未去空格值</span>
        </div>
        <div class="jfb-head">🔗 文本连接对比 · 双向外联补充（可选）
          <label style="display:inline-flex;align-items:center;gap:6px;margin-left:10px;font-weight:400;">
            <input type="checkbox" v-model="form.join_enabled" :disabled="!editing" />启用关联
          </label>
          <span class="hint">A、B 各自按目录与命名规则匹配外联文本，把取数栏位原生追加在原文之后展示/导出；外联差异只高亮，不改变原行状态与差异计数</span>
        </div>
        <div class="form-grid" v-if="form.join_enabled">
          <div class="field mono"><label>关联键栏位（1-based，可空 = 默认主键）</label>
            <input v-model="form.join_key_seq" :readonly="!editing" placeholder="留空用主键，如 1" /></div>
          <div class="field mono"><label>外联内键栏位（1-based，外联文件中按该列值匹配关联键；留空 = 直接取首条）</label>
            <input v-model="form.join_target_key_seq" :readonly="!editing" placeholder="如 1；留空取首条" /></div>
          <div class="field mono"><label>取数列（1-based，多列 / 分隔，必填）</label>
            <input v-model="form.join_fetch_seq" :readonly="!editing" placeholder="如 4/5" /></div>
          <div class="field mono"><label>命名规则模板（必填；支持 {key} 占位、* ? 通配、真 gzip 自动解压）</label>
            <input v-model="form.join_file_pattern" :readonly="!editing" placeholder="如 EXT_{key}.txt 或 ref_*.txt" spellcheck="false" /></div>
          <div class="field"><label>外联目录 A（留空 = A 源文件所在目录）</label>
            <input v-model="form.join_dir_a" :readonly="!editing" placeholder="如 O:/Data/extA（可空）" spellcheck="false" /></div>
          <div class="field"><label>外联目录 B（留空 = B 源文件所在目录）</label>
            <input v-model="form.join_dir_b" :readonly="!editing" placeholder="如 O:/Data/extB（可空）" spellcheck="false" /></div>
          <div class="field"><label>补充区标签（可空）</label>
            <input v-model="form.join_label" :readonly="!editing" placeholder="如 客户信息" /></div>
          <div class="field mono"><label>外联分隔符（留空默认源分隔符）</label>
            <input v-model="form.join_delimiter" :readonly="!editing" placeholder="留空默认源分隔符" /></div>
          <div class="field"><label>外联编码（留空 = auto）</label>
            <input v-model="form.join_encoding" :readonly="!editing" placeholder="auto" /></div>
          <div class="field mono"><label>外联尾部前缀（留空默认 |||||）</label>
            <input v-model="form.join_trailer_prefix" :readonly="!editing" placeholder="留空默认 |||||" /></div>
        </div>
      </div>
      <div class="field mono" style="margin-top:12px;">
        <label>按列正则替换（JSON，列 1-based）</label>
        <textarea v-model="form.replace_rules_text" rows="2" :readonly="!editing" placeholder="（无）"></textarea>
      </div>
      <!-- 条件对比组（[] 段）：行按条件首中路由；组内子规则（条件 → KEY/OMIT/IGN 覆盖顶层令牌）顺序首中生效；未命中走顶层默认规则 -->
      <div class="cond-groups-editor" style="margin-top:12px;">
        <div class="cge-head"><b>条件对比组</b>
          <button v-if="editing" class="mini-btn" @click="addCondGroup">＋ 添加条件组</button>
          <span class="hint" style="margin-left:8px;">组间按顺序首中生效；组内子规则按顺序首中生效；子规则 KEY/OMIT/IGN 留空 = 继承上方顶层令牌；未命中任何条件的行走顶层默认规则</span>
        </div>
        <div class="cge-group" v-for="(g, gi) in form.cond_groups" :key="gi">
          <div class="cge-row">
            <span class="cge-badge">{{ 'COND' + (gi + 1) }}</span>
            <input class="cge-name" v-model="g.name" :readonly="!editing" placeholder="组名（可空）" />
            <template v-if="editing">
              <button class="mini-btn" @click="moveCondGroup(gi, -1)" :disabled="gi === 0">↑</button>
              <button class="mini-btn" @click="moveCondGroup(gi, 1)" :disabled="gi === form.cond_groups.length - 1">↓</button>
              <button class="mini-btn danger" @click="delCondGroup(gi)">删除</button>
            </template>
          </div>
          <div class="cge-sub" v-for="(s, si) in g.rules" :key="si">
            <span class="cge-sub-label">条件</span>
            <input class="cge-cond mono" v-model="s.cond" :readonly="!editing" placeholder="条件，如 5<3 或 5=1/2/3,7=A*" />
            <input class="cge-seq mono" v-model="s.key_seq" :readonly="!editing" placeholder="KEY 如 3/5/7" />
            <input class="cge-seq mono" v-model="s.omit_seq" :readonly="!editing" placeholder="OMIT" />
            <input class="cge-seq mono" v-model="s.ignore_seq" :readonly="!editing" placeholder="IGN" />
            <template v-if="editing">
              <button class="mini-btn" @click="moveSub(g, si, -1)" :disabled="si === 0">↑</button>
              <button class="mini-btn" @click="moveSub(g, si, 1)" :disabled="si === g.rules.length - 1">↓</button>
              <button class="mini-btn danger" @click="delSub(g, si)" :disabled="g.rules.length <= 1">删除</button>
            </template>
          </div>
          <div v-if="editing" style="margin-top:4px;">
            <button class="mini-btn" @click="addSub(g)">＋ 添加子规则</button>
          </div>
        </div>
        <p class="hint" v-if="!form.cond_groups.length" style="margin:4px 0 0;">
          未配置条件组 = 全部行走上方顶层规则（与现有行为一致）。</p>
      </div>
      <div class="error-box" v-if="err" style="margin-top:12px;">{{ err }}</div>
      <div v-if="toast" style="margin-top:10px; color:var(--eq-bar); font-size:13px;">✓ {{ toast }}</div>
    </div>
  </div>`,
};

/* ---------- 结果视图 ---------- */
const ResultView = {
  components: { ZonePanel, ConfigPanel },
  props: ["jobId", "encodings", "backBatch", "backTasks"],
  emits: ["rerun", "back"],
  setup(props, { emit }) {
    const { scrollSyncOn, toggle: toggleScrollSync } = useScrollSyncToggle(); // A/B 滚动联动开关
    const meta = ref(null);
    const summary = ref(null);
    const zoneCounts = ref({});
    const error = ref("");
    const skipSet = ref(new Set());
    const columnNames = ref([]);
    const dynCols = ref([]);          // CTIS 动态栏位虚拟子列描述（meta.dyn_cols）
    const condTips = ref([]);         // 条件对比徽章悬浮文本（下标 0..G-1 = COND1..，末位 = 默认组）
    const monitorMap = ref({});       // 关注栏位类型映射（col_seq → {field_type,type_label,…}）：差异栏位 [X-YYYY] 前缀
    const DYN_VBASE = 1000000;
    const ai = reactive({ enabled: false, model: "", loading: false, content: "", error: "" });
    // 知识关联分析（白名单内对比专属）：enabled 来自 meta.knowledge_enabled；报告独立于 ai.content
    const kb = reactive({ enabled: false, loading: false, content: "", error: "" });
    // 记录评议(note) + 全局搜索
    const notes = ref({});               // { key: {note, zone, updated_at} }
    const zoneNoteCounts = ref({});      // { zone: count }
    const notesNonce = ref(0);           // bump 通知分区按 note 过滤时重载
    const globalQ = ref("");
    const globalApplied = ref(false);    // 是否已应用全局搜索
    const globalNonce = ref(0);          // bump 驱动三个数据分区同步检索
    let timer = null;

    async function load() {
      try {
        const r = await api(`/api/jobs/${props.jobId}/meta`);
        meta.value = r.meta; summary.value = r.summary; zoneCounts.value = r.zone_counts || {};
        kb.enabled = !!r.meta.knowledge_enabled;
        const cfg = r.meta.config || {};
        const s = new Set([...(cfg.omit_columns || []), ...(cfg.ignore_columns || [])]);
        skipSet.value = s;
        columnNames.value = cfg.column_names || [];
        dynCols.value = r.meta.dyn_cols || [];
        condTips.value = buildCondTips(cfg, r.meta.cond_groups || []);
        if (r.meta.status === "running" || r.meta.status === "pending") {
          timer = setTimeout(load, 600);
        }
      } catch (e) { error.value = e.message; }
      loadMonitor();
    }
    // 关注栏位类型映射（col_seq → 行）：差异栏位详情 [X-YYYY] 前缀用；未导入/未命中为空
    async function loadMonitor() {
      try {
        const d = await api(`/api/jobs/${props.jobId}/discard-cols`);
        const m = {};
        for (const row of (d.rows || [])) m[row.col_seq] = row;
        monitorMap.value = m;
      } catch (e) { /* 作业不存在/未完成等：前缀静默缺失 */ }
    }
    async function loadAi() {
      try { const r = await api("/api/ai/status"); ai.enabled = r.enabled; ai.model = r.model; }
      catch (e) {}
    }
    // 已有知识关联分析报告回显（切到结果页时读取；作业未分析过则 exists=false）
    async function loadKnowledgeAnalysis() {
      try {
        const r = await api(`/api/jobs/${props.jobId}/knowledge-analysis`);
        kb.content = r.exists ? (r.content || "") : "";
      } catch (e) { /* 回显失败静默：按钮重新分析即可 */ }
    }
    async function runKnowledgeAnalyze() {
      kb.loading = true; kb.error = "";
      try {
        const r = await jpost(`/api/jobs/${props.jobId}/analyze-knowledge`, {});
        kb.content = r.content;
        notify("知识关联分析完成");
      } catch (e) { kb.error = e.message; }
      finally { kb.loading = false; }
    }
    async function loadNotes() {
      try {
        const r = await api(`/api/jobs/${props.jobId}/notes`);
        notes.value = r.notes || {}; zoneNoteCounts.value = r.zone_note_counts || {};
      } catch (e) {}
    }
    onMounted(() => { load(); loadAi(); loadNotes(); loadKnowledgeAnalysis(); });
    watch(() => props.jobId, () => {
      meta.value = null; summary.value = null; ai.content = ""; ai.error = "";
      kb.enabled = false; kb.content = ""; kb.error = "";
      notes.value = {}; zoneNoteCounts.value = {}; globalQ.value = ""; globalApplied.value = false;
      monitorMap.value = {};
      load(); loadNotes(); loadKnowledgeAnalysis();
    });

    // ---- 全局搜索：驱动三个数据分区 ----
    function doGlobalSearch() { globalApplied.value = !!globalQ.value.trim(); globalNonce.value++; }
    function clearGlobal() { globalQ.value = ""; globalApplied.value = false; globalNonce.value++; }

    // ---- 记录评议：单条保存（空=删除），并在全局搜索态下询问是否批量标记 ----
    async function onSaveNote(payload) {
      // payload: { key, note, zone }
      try {
        await jpost(`/api/jobs/${props.jobId}/notes`, { key: payload.key, note: payload.note, zone: payload.zone });
        // 全局搜索命中多条时，询问是否对全部筛选结果标记相同评议（仅在“新增/修改”而非删除时）
        const txt = (payload.note || "").trim();
        if (txt && globalApplied.value && globalQ.value.trim()) {
          if (await askConfirm(`当前已用全局搜索「${globalQ.value.trim()}」筛选，是否对全部命中的记录标记相同评议？`, { okText: "批量标记" })) {
            const r = await jpost(`/api/jobs/${props.jobId}/notes/bulk`, { q: globalQ.value.trim(), note: txt });
            notify(`已对 ${r.count} 条命中记录写入相同评议。`);
          }
        }
        await loadNotes();
        notesNonce.value++;   // 通知按 note 过滤的分区重载
      } catch (e) { notify("评议保存失败: " + e.message, "error"); }
    }

    // ---- 主键重复 TOP10（排查面板）与增量过滤统计 ----
    const dupTopA = computed(() => (summary.value || {}).dup_top_a || []);
    const dupTopB = computed(() => (summary.value || {}).dup_top_b || []);
    const incrText = computed(() => {
      const inc = meta.value && meta.value.incr;
      if (!inc) return "";
      const vals = (inc.values || []).filter(v => v && v.trim()).join(" & ");
      return "栏位 " + (inc.fields || []).join(",") + (vals ? " = " + vals : "");
    });

    const trailerChips = computed(() => {
      const tf = (summary.value && summary.value.trailer_fields) || {};      return Object.keys(tf).map(k => ({ key: k, ...tf[k] }));
    });

    // 条件对比徽章悬浮文本：cfg.cond_defs（组定义）+ meta.cond_groups（组统计）→ ["COND1…", …, "默认…"]
    // 组内未覆盖的令牌（key/omit/ignore 为 null）按顶层规则展示（与引擎继承语义一致）
    function buildCondTips(cfg, stats) {
      const defs = cfg.cond_defs || [];
      if (!defs.length) return [];
      const nm = columnNames.value || [];
      const colNameOf = (n) => {
        const name = nm[n - 1];
        return name ? n + "-" + name : String(n);
      };
      const seqNames = (seqStr) => (seqStr || "").split("/").filter(x => x).map(x => colNameOf(parseInt(x, 10))).join(",");
      const ruleDesc = (keySeq, omitSeq, ignSeq) => {
        const parts = [];
        if (keySeq) parts.push("KEYSEQ：" + seqNames(keySeq));
        if (omitSeq) parts.push("OMIT：" + seqNames(omitSeq));
        if (ignSeq) parts.push("IGN：" + seqNames(ignSeq));
        return parts.join("；") || "（无规则覆盖）";
      };
      const counts = (st) => st ? ` ｜ 行数 A ${st.a_rows ?? 0} · B ${st.b_rows ?? 0} · 差异 ${st.diff ?? 0}` : "";
      const ignSeqOf = (cfg2) => (cfg2.ignore_columns || []).map(x => x + 1).join("/") || null;
      const out = [];
      for (let i = 0; i < defs.length; i++) {
        const d = defs[i];
        const head = "COND" + (i + 1) + (d.name ? "（" + d.name + "）" : "") + " ";
        const dKey = d.key_seq || cfg.key_seq || "";
        const dOmit = d.omit_seq || cfg.omit_seq || "";
        const dIgn = d.ignore_seq || ignSeqOf(cfg);
        out.push(head + ruleDesc(dKey, dOmit, dIgn) + counts(stats[i]));
      }
      out.push("默认（顶层规则兜底） " + ruleDesc(cfg.key_seq, cfg.omit_seq, ignSeqOf(cfg))
              + counts(stats.length ? stats[stats.length - 1] : null));
      return out;
    }

    // 差异列差异度：列出全部有差异的列，按频次降序（freq 键经 JSON 后为字符串），附列名
    // CTIS 虚拟子列：编号显示 107-1B 短标签、名称用完整列名
    const diffConcentration = computed(() => {
      const s = summary.value;
      if (!s || !s.diff_col_freq) return [];
      const diff = s.diff || 0;
      const names = columnNames.value || [];
      const dynByIndex = {};
      for (const d of (dynCols.value || [])) dynByIndex[d.index] = d;
      return Object.keys(s.diff_col_freq)
        .map(k => {
          const i = Number(k);
          if (i >= DYN_VBASE) {
            const d = dynByIndex[i] || {};
            return { col: d.parent_label + '-' + (d.sub || i), name: (d.name || ""), count: s.diff_col_freq[k],
                     pct: diff ? (s.diff_col_freq[k] * 100 / diff) : 0 };
          }
          return { col: i + 1, name: (names[i] || ""), count: s.diff_col_freq[k],
                   pct: diff ? (s.diff_col_freq[k] * 100 / diff) : 0 };
        })
        .sort((a, b) => b.count - a.count);
    });
    // 默认仅展示前 30 行，其余点「加载更多」逐步展开
    const CONC_PAGE = 30;
    const concShown = ref(CONC_PAGE);
    // 切换作业 / summary 变化时重置展示行数
    watch(diffConcentration, () => { concShown.value = CONC_PAGE; });
    const concList = computed(() => diffConcentration.value.slice(0, concShown.value));
    function loadMoreConc() {
      concShown.value = Math.min(concShown.value + CONC_PAGE, diffConcentration.value.length);
    }

    async function runAnalyze() {
      ai.loading = true; ai.error = ""; ai.content = "";
      try {
        const r = await jpost(`/api/jobs/${props.jobId}/analyze`, { model: ai.model || null });
        ai.content = r.content;
      } catch (e) { ai.error = e.message; }
      finally { ai.loading = false; }
    }
    function exportUrl(zone) { return `/api/jobs/${props.jobId}/export?zone=${zone}`; }
    function onRerun(id) { emit("rerun", id); }
    const aiHtml = computed(() => renderMarkdown(ai.content));
    const kbHtml = computed(() => renderMarkdown(kb.content));
    const sourceA = computed(() => srcA(meta.value && meta.value.config));
    const sourceB = computed(() => srcB(meta.value && meta.value.config));
    // 返回键文案：按进入来源区分（批次 / 任务管理 / 作业列表）
    const backText = computed(() => props.backBatch ? "返回批次列表" : (props.backTasks ? "返回任务管理" : "返回作业列表"));

    // 失败作业重试：failed/stopped → pending 重新入队（解压型作业会重建解压组）
    async function retryJob() {
      try {
        await jpost(`/api/jobs/${props.jobId}/retry`, {});
        if (meta.value) meta.value.status = "pending"; // load() 发现 pending 会按既有轮询续期刷新
        notify("已重新提交执行");
        load();
      } catch (e) { notify(e.message, "error"); }
    }

    async function editLabel() {
      const cur = (meta.value && meta.value.label) || "";
      const v = await askInput({ title: "设置标签", message: "留空即清除标签", value: cur, placeholder: "标签内容" });
      if (v === null) return;
      try { await jpost("/api/jobs/" + props.jobId + "/label", { label: v });
            if (meta.value) meta.value.label = v; }
      catch (e) { notify(e.message, "error"); }
    }

    return { meta, summary, zoneCounts, error, skipSet, columnNames, dynCols, trailerChips, monitorMap,
             condTips, diffConcentration, concList, concShown, loadMoreConc,
             dupTopA, dupTopB, incrText,
             ai, aiHtml, runAnalyze, exportUrl, onRerun, fmtTime, fmtDur, editLabel, backText, retryJob,
             kb, kbHtml, runKnowledgeAnalyze,
             sourceA, sourceB, goBack: () => emit("back"),
             notes, zoneNoteCounts, notesNonce, globalQ, globalApplied, globalNonce,
             doGlobalSearch, clearGlobal, onSaveNote, scrollSyncOn, toggleScrollSync, linkSummaryLine };
  },
  template: `
  <div>
    <div class="error-box" v-if="error">{{ error }}</div>
    <div class="loading" v-else-if="!meta">加载中…</div>
    <template v-else>
      <PageHeader :back-text="backText" @back="goBack" title="对比结果">
        <template #meta>
          <span class="jid">{{ meta.job_id }}</span>
          <span class="nick-badge" v-if="(meta.config||{}).nickname">{{ meta.config.nickname }}</span>
          <span class="group-badge" v-if="(meta.config||{}).group">归属组 {{ meta.config.group }}</span>
          <span class="group-badge" v-if="meta.label" :title="meta.label">🏷 {{ meta.label }}</span>
          <button class="mini-btn" @click="editLabel">{{ meta.label ? '改标签' : '加标签' }}</button>
          <span class="badge-status" :class="meta.status">{{ meta.status }}</span>
          <span v-if="meta.incr_state" class="badge-incr" :class="{ 'incr-empty': meta.incr_state === '增量-空文本' }"
                title="增量过滤（ADDMOD）已生效：仅对比条件命中的行">⤴ {{ meta.incr_state }}</span>
          <span v-if="meta.key_warning" class="badge-keywarn" title="主键配置在新旧文本中存在重复键，无法唯一定位记录，该对比配置需要重检">⚠ 主键重复·配置需重检</span>
        </template>
        <template #actions>
          <button class="mini-btn sync-toggle" :class="{ off: !scrollSyncOn }" @click="toggleScrollSync"
                  :title="scrollSyncOn ? '明细展开后 A/B 两侧横向滚动联动中；点击改为两侧独立滚动' : '当前两侧独立滚动；点击恢复联动'">
            {{ scrollSyncOn ? '🔗 两侧联动：开' : '🔗 两侧联动：关' }}</button>
          <a class="mini-btn" :href="'/api/jobs/' + jobId + '/export-all'"
             title="将三个数据分区（差异/未匹配/完全匹配）合并导出为单个 Excel（含概览/评议note，单元格全文本）">⬇ 全部导出 Excel</a>
        </template>
      </PageHeader>
      <!-- 主键重复 TOP10 排查面板：A/B 侧各列前 10 个重复键值与次数 -->
      <div class="card dup-card" v-if="meta.key_warning && (dupTopA.length || dupTopB.length)">
        <div class="card-head">⚠ 重复键 TOP10（主键唯一性检测 · 供排查主键配置）</div>
        <div class="card-body dup-panel">
          <div class="dup-col">
            <div class="dup-title">{{ sourceA }} 侧重复键</div>
            <div class="dup-item" v-for="d in dupTopA" :key="'a' + d.key"><code>{{ d.key }}</code><span class="cnt">{{ d.count }} 次</span></div>
            <div class="empty" v-if="!dupTopA.length">无</div>
          </div>
          <div class="dup-col">
            <div class="dup-title">{{ sourceB }} 侧重复键</div>
            <div class="dup-item" v-for="d in dupTopB" :key="'b' + d.key"><code>{{ d.key }}</code><span class="cnt">{{ d.count }} 次</span></div>
            <div class="empty" v-if="!dupTopB.length">无</div>
          </div>
        </div>
      </div>
      <!-- 运行中 -->
      <div class="card" v-if="meta.status === 'running' || meta.status === 'pending'">
        <div class="card-body">
          <div style="margin-bottom:10px;">作业 <b>{{ meta.job_id }}</b> · {{ meta.message || '处理中' }}</div>
          <div class="progress"><span :style="{ width: ((meta.progress||0)*100).toFixed(1) + '%' }"></span></div>
        </div>
      </div>
      <div class="error-box" v-else-if="meta.status === 'error'">
        对比失败：{{ meta.error }}
        <button class="mini-btn" style="margin-left:10px;" @click="retryJob">↻ 重新执行</button>
      </div>

      <!-- Brief Summary -->
      <div class="card" v-if="summary">
        <div class="card-head">📊 对比概览</div>
        <div class="card-body">
          <div class="summary-metrics">
            <div class="metric total"><div class="num">{{ summary.total_a }}</div><div class="lbl">{{ sourceA }} 总行数（数据{{summary.data_rows_a}}+尾部{{summary.trailer_rows_a}}）</div></div>
            <div class="metric total"><div class="num">{{ summary.total_b }}</div><div class="lbl">{{ sourceB }} 总行数（数据{{summary.data_rows_b}}+尾部{{summary.trailer_rows_b}}）</div></div>
            <div class="metric eq"><div class="num">{{ summary.equal }}</div><div class="lbl">完全匹配</div></div>
            <div class="metric diff"><div class="num">{{ summary.diff }}</div><div class="lbl">键匹配但有差异</div></div>
            <div class="metric only"><div class="num">{{ summary.only_a }}</div><div class="lbl">仅 {{ sourceA }} 存在</div></div>
            <div class="metric only"><div class="num">{{ summary.only_b }}</div><div class="lbl">仅 {{ sourceB }} 存在</div></div>
          </div>
          <div class="trailer-fields" v-if="trailerChips.length">
            <div class="chip" :class="c.equal ? 'ok' : 'bad'" v-for="c in trailerChips" :key="c.key">
              <span class="k">{{ c.key }}</span>
              <span>{{ sourceA }}={{ c.a }} · {{ sourceB }}={{ c.b }}</span>
              <span class="badge">{{ c.equal ? '一致' : '不一致' }}</span>
            </div>
          </div>
          <!-- 差异列差异度：列出全部有差异的列（默认前 30，可加载更多） -->
          <div class="concentration" v-if="diffConcentration.length">
            <div class="conc-title">差异列差异度（共 {{ diffConcentration.length }} 列）</div>
            <div class="conc-row" v-for="c in concList" :key="c.col">
              <span class="conc-col" :title="'列 ' + c.col + (c.name ? ' · ' + c.name : '')">列 {{ c.col }}<span v-if="c.name" class="conc-name"> · {{ c.name }}</span></span>
              <span class="conc-bar"><span :style="{ width: c.pct.toFixed(1) + '%' }"></span></span>
              <span class="conc-num">{{ c.count }} 次 · {{ c.pct.toFixed(1) }}%</span>
            </div>
            <div class="conc-more" v-if="concShown < diffConcentration.length">
              <button class="btn ghost" @click="loadMoreConc">
                加载更多（已显示 {{ concShown }} / {{ diffConcentration.length }}）
              </button>
            </div>
          </div>
          <div class="incr-line" v-if="meta.incr">⤴ 增量过滤（{{ incrText }}）：{{ sourceA }} {{ meta.incr.a_before }}→{{ meta.incr.a_after }} 行 · {{ sourceB }} {{ meta.incr.b_before }}→{{ meta.incr.b_after }} 行</div>
          <div class="incr-line" v-if="meta.dyn_warnings && meta.dyn_warnings.length">⚠ CTIS 动态栏位告警：{{ meta.dyn_warnings.join('；') }}</div>
          <div class="join-line" v-if="meta.join">
            {{ linkSummaryLine(meta.join, meta.join.mode === 'custom' ? '自定义格式' : meta.join.mode === 'textline' ? '普通文本' : '标准') }}
            <span class="join-err" v-if="meta.join.error">⚠ {{ meta.join.error }}</span>
          </div>
          <div style="margin-top:12px; font-size:12px; color:var(--text-soft);">
            触发时间 {{ fmtTime(meta.created_at) }} · 完成时间 {{ fmtTime(meta.finished_at) }}<span v-if="meta.started_at && meta.finished_at"> · ⏱ 耗时 {{ fmtDur(meta.finished_at - meta.started_at) }}</span><span v-if="meta.locked"> · 🔒 已锁定</span><br/>
            编码 {{ sourceA }}={{ meta.detected_encoding_a }} · {{ sourceB }}={{ meta.detected_encoding_b }}
            <span v-if="meta.used_disk_fallback"> · ⚠ 已启用磁盘回退</span>
            <span v-if="summary.recnum_check_a===false || summary.recnum_check_b===false"> · ⚠ RecNum 校验不一致</span>
          </div>
        </div>
      </div>

      <!-- 本次配置展览 + 重跑 -->
      <ConfigPanel v-if="meta.config" :meta="meta" :encodings="encodings" @rerun="onRerun" />

      <!-- 关注字段监测（昵称命中才有内容） -->
      <DiscardCard :job-id="jobId" />

      <!-- AI 优化建议 -->
      <div class="card" v-if="summary">
        <div class="card-head">🤖 AI 优化建议
          <div class="head-actions">
            <input v-if="ai.enabled" v-model="ai.model" class="ai-model-input" placeholder="模型" />
            <button v-if="ai.enabled" class="btn sm" @click="runAnalyze" :disabled="ai.loading">
              {{ ai.loading ? '分析中…' : '生成建议' }}
            </button>
            <button v-if="ai.enabled && kb.enabled" class="btn sm" @click="runKnowledgeAnalyze" :disabled="kb.loading"
                    title="知识关联分析：注入人工登记知识库（config.ini [ai] 白名单内对比专属，未开启的对比不显示本按钮）">
              {{ kb.loading ? '分析中…' : '🧠 关联知识分析' }}
            </button>
          </div>
        </div>
        <div class="card-body">
          <div v-if="!ai.enabled" class="ai-hint">未启用 AI。请到「设置」页配置大模型 base_url 与 API Key 后使用。</div>
          <div v-else-if="ai.error" class="error-box">{{ ai.error }}</div>
          <div v-else-if="ai.content" class="ai-content md" v-html="aiHtml"></div>
          <div v-else class="ai-hint">点击「生成建议」，将本次<b>聚合统计</b>（不含任何单元格原始值）交由大模型分析。</div>
        </div>
      </div>

      <!-- 知识关联分析（白名单内对比专属）：点「🧠 关联知识分析」生成，独立于上方 AI 优化建议 -->
      <div class="card" v-if="summary && kb.enabled && (kb.content || kb.error)">
        <div class="card-head">🧠 关联知识分析
          <div class="head-actions">
            <button class="mini-btn" @click="runKnowledgeAnalyze" :disabled="kb.loading"
                    :title="kb.loading ? '分析中…' : '按当前知识库重新分析'">↻ 重新分析</button>
          </div>
        </div>
        <div class="card-body">
          <div v-if="kb.error" class="error-box">{{ kb.error }}</div>
          <div v-else-if="kb.content" class="ai-content md" v-html="kbHtml"></div>
          <div v-else class="ai-hint">正在分析…</div>
        </div>
      </div>

      <!-- 全局搜索：作用于下方三个数据分区 -->
      <div class="card" v-if="summary">
        <div class="card-body global-search-bar">
          <span class="gs-label">🔎 全局搜索</span>
          <input class="global-search" v-model="globalQ" @keyup.enter="doGlobalSearch"
                 placeholder="按键值模糊搜索，作用于下方「匹配但有差异 / 未匹配 / 完全匹配」三个分区" />
          <button class="btn" style="padding:6px 16px;" @click="doGlobalSearch">搜索</button>
          <button class="btn ghost" v-if="globalApplied" @click="clearGlobal">清除</button>
          <span class="hint" v-if="globalApplied">已对三个数据分区应用搜索：{{ globalQ }}</span>
        </div>
      </div>

      <!-- 三分区 + trailer -->
      <template v-if="summary">
        <ZonePanel :job-id="jobId" zone="diff" label="🔴 匹配但有差异" :total="zoneCounts.diff||0"
                   :skip-set="skipSet" :column-names="columnNames" :dyn-cols="dynCols" :source-a="sourceA" :source-b="sourceB" :open-by-default="true" :records-open="false" :page-size="10"
                   :export-url="'/api/jobs/' + jobId + '/export?mode=diff'" export-label="⬇ 差异对比Excel"
                   export-title="差异对比 Excel：Sheet1 总览（配置/时间/数量对比/头部字段对照/差异栏位分布）+ Sheet2 差异记录详情"
                   :extra-exports="[
                     { url: '/api/jobs/' + jobId + '/export?mode=fields', label: '⬇ 仅差异栏位', title: '仅差异栏位导出：一条字段差异一行（键值/栏位号/栏位名/两侧取值）' },
                     { url: '/api/jobs/' + jobId + '/export?mode=collect', label: '⬇ 差异采集表(xlsx)', title: '差异采集对比案例 Excel（CollectComparisonCaseTemplate 20 列）' }]"
                   :monitor-map="monitorMap" :cond-tips="condTips" :join="meta.join"
                   :supports-note="true" :notes="notes" :note-count="zoneNoteCounts.diff||0" :ext-query="globalQ" :ext-query-nonce="globalNonce" :notes-nonce="notesNonce" @save-note="onSaveNote" />
        <ZonePanel :job-id="jobId" zone="unmatched" label="⬛ 未匹配（仅单侧存在）" :total="zoneCounts.unmatched||0"
                   :skip-set="skipSet" :column-names="columnNames" :dyn-cols="dynCols" :source-a="sourceA" :source-b="sourceB" :open-by-default="false" :records-open="false" :page-size="10" :export-url="exportUrl('unmatched')"
                   :monitor-map="monitorMap" :cond-tips="condTips" :join="meta.join"
                   :supports-note="true" :notes="notes" :note-count="zoneNoteCounts.unmatched||0" :ext-query="globalQ" :ext-query-nonce="globalNonce" :notes-nonce="notesNonce" @save-note="onSaveNote" />
        <ZonePanel :job-id="jobId" zone="equal" label="🟢 完全匹配（默认折叠）" :total="zoneCounts.equal||0"
                   :skip-set="skipSet" :column-names="columnNames" :dyn-cols="dynCols" :source-a="sourceA" :source-b="sourceB" :open-by-default="false" :records-open="false" :page-size="10" :export-url="exportUrl('equal')"
                   :monitor-map="monitorMap" :cond-tips="condTips" :join="meta.join"
                   :supports-note="true" :notes="notes" :note-count="zoneNoteCounts.equal||0" :ext-query="globalQ" :ext-query-nonce="globalNonce" :notes-nonce="notesNonce" @save-note="onSaveNote" />
        <ZonePanel :job-id="jobId" zone="trailer" label="🔵 尾部信息对比" :total="zoneCounts.trailer||0"
                   :skip-set="skipSet" :column-names="columnNames" :dyn-cols="dynCols" :source-a="sourceA" :source-b="sourceB" :open-by-default="true" :records-open="false" :page-size="10" :export-url="exportUrl('trailer')" :join="meta.join" />
      </template>
    </template>
  </div>`,
};

/* ---------- 提交表单 ---------- */
/* 增量条件模态框（ADDMOD）：逐文本填过滤条件值，50 条/页，单行可应用到全部（按栏位号匹配复制）。 */
const IncrCondModal = {
  props: ["rows"], // [{nickname, file_name, addmod:[2,5]}]
  emits: ["confirm", "cancel"],
  setup(props, { emit }) {
    const conds = ref(props.rows.map(() => [])); // 每行与该行 addmod 顺序对齐的值数组
    const page = ref(1);
    const pageSize = 50;
    const totalPages = computed(() => Math.max(1, Math.ceil(props.rows.length / pageSize)));
    const pageRows = computed(() => props.rows
        .map((r, i) => ({ ...r, idx: i }))
        .slice((page.value - 1) * pageSize, page.value * pageSize));
    const enabledCount = computed(() => conds.value.filter(c => (c || []).some(v => v && v.trim())).length);
    const val = (ri, fi) => ((conds.value[ri] || [])[fi]) || "";
    const setVal = (ri, fi, v) => {
      if (!conds.value[ri]) conds.value[ri] = [];
      conds.value[ri][fi] = v;
    };
    // 应用到全部：按栏位号匹配复制当前行已填的各列值
    function applyAll(ri) {
      const src = props.rows[ri] || {};
      props.rows.forEach((r, i) => {
        if (i === ri) return;
        if (!conds.value[i]) conds.value[i] = [];
        (src.addmod || []).forEach((f, fi) => {
          const tfi = (r.addmod || []).indexOf(f);
          if (tfi >= 0) conds.value[i][tfi] = (conds.value[ri] || [])[fi] || "";
        });
      });
    }
    function confirm() {
      emit("confirm", props.rows.map((r, i) => (r.addmod || []).map((f, fi) => val(i, fi).trim())));
    }
    return { conds, page, pageSize, totalPages, pageRows, enabledCount, val, setVal, applyAll, confirm };
  },
  template: `
  <div class="modal-mask" @click.self="$emit('cancel')">
    <div class="modal incr-modal" role="dialog" aria-modal="true">
      <div class="modal-head">增量过滤条件（ADDMOD）
        <button class="modal-x" @click="$emit('cancel')" title="取消" aria-label="关闭">✕</button></div>
      <div class="modal-body">
        <p class="incr-tip">各栏位条件 <b>同时满足</b> 才保留该行（栏位内逗号分隔多值任一命中）；留空 = 该文本不过滤、按全量对比。本批共 {{ rows.length }} 个文本，启用 {{ enabledCount }} 个。</p>
        <table class="incr-table">
          <thead><tr><th style="width:38%;">文本项</th><th>过滤条件值（按栏位）</th><th style="width:86px;"></th></tr></thead>
          <tbody>
            <tr v-for="r in pageRows" :key="r.idx">
              <td class="incr-file"><span class="nick">{{ r.nickname }}</span><code>{{ r.file_name }}</code></td>
              <td>
                <span class="incr-cell" v-for="(f, fi) in (r.addmod || [])" :key="f">
                  <label>栏位{{ f }}</label>
                  <input :value="val(r.idx, fi)" @input="setVal(r.idx, fi, $event.target.value)"
                         placeholder="值1,值2" />
                </span>
                <span v-if="!(r.addmod || []).length" class="incr-none">（该规则未配置 ADDMOD，全量对比）</span>
              </td>
              <td><button class="mini-btn" @click="applyAll(r.idx)" title="把本行已填的各栏位值复制到全部文本">应用到全部</button></td>
            </tr>
          </tbody>
        </table>
        <div class="zone-pager" v-if="totalPages > 1">
          <button class="mini-btn" :disabled="page <= 1" @click="page--">‹ 上一页</button>
          <span>第 {{ page }} / {{ totalPages }} 页（每页 {{ pageSize }} 条）</span>
          <button class="mini-btn" :disabled="page >= totalPages" @click="page++">下一页 ›</button>
        </div>
      </div>
      <div class="modal-foot">
        <button class="btn ghost" @click="$emit('cancel')">取消</button>
        <button class="btn primary" @click="confirm">确认提交（增量 {{ enabledCount }} / {{ rows.length }}）</button>
      </div>
    </div>
  </div>`,
};

const SubmitForm = {
  components: { SeqField, IncrCondModal },
  props: ["encodings", "ctis"],
  emits: ["submitted", "batched"],
  setup(props, { emit }) {
    const form = reactive({
      mode: "dirs",
      dir_a: "", dir_b: "", file_glob: "01A***0*.v01",
      path_a: "", path_b: "",
      config_text: "",
      nickname: "", delimiter: " | ", trailer_prefix: "|||||",
      encoding_a: "auto", encoding_b: "auto",
      source_a: "A", source_b: "B",
      key_seq: "", omit_seq: "", pri_seq: "", addmod: "",
      replace_rules_text: "",
      cond_groups: [],
      batch_config_file: "__all__",
      batch_group: "",
      column_names: [],
      label: "",
    });
    const uploadsA = ref([]); const uploadsB = ref([]);
    const busy = ref(false); const err = ref(""); const toast = ref("");
    // 增量条件模态框状态（open 时由 IncrCondModal 渲染，confirm/cancel 经 resolve 回到提交流程）
    const incrModal = reactive({ open: false, rows: [], resolve: null });
    function openIncrModal(rows) {
      return new Promise(resolve => { incrModal.rows = rows; incrModal.open = true; incrModal.resolve = resolve; });
    }
    function onIncrConfirm(conds) { incrModal.open = false; if (incrModal.resolve) incrModal.resolve(conds); incrModal.resolve = null; }
    function onIncrCancel() { incrModal.open = false; if (incrModal.resolve) incrModal.resolve(null); incrModal.resolve = null; }

    // 对比批次/轮次输入框（目录对比提交前弹出）：可留空；下拉默认 P2703/P2711 与 1~4，新输入值记忆到 localStorage
    const CMP_BATCH_KEY = "td_cmp_batches"; const CMP_ROUND_KEY = "td_cmp_rounds";
    function loadOpts(key, dft) {
      try { return [...new Set([...dft, ...(JSON.parse(localStorage.getItem(key) || "[]") || [])])]; }
      catch (e) { return [...dft]; }
    }
    const caseModal = reactive({ open: false, batch: "", round: "", resolve: null,
      batches: loadOpts(CMP_BATCH_KEY, ["P2703", "P2711"]), rounds: loadOpts(CMP_ROUND_KEY, ["1", "2", "3", "4"]) });
    function openCaseModal() {
      caseModal.batch = ""; caseModal.round = "";
      return new Promise(resolve => { caseModal.open = true; caseModal.resolve = resolve; });
    }
    function onCaseConfirm() {
      caseModal.open = false;
      const val = (s) => (s || "").trim();
      try { // 新批次/轮次记忆（本地，最多各存 20 个）
        if (val(caseModal.batch) && !caseModal.batches.includes(val(caseModal.batch))) {
          caseModal.batches.push(val(caseModal.batch));
          localStorage.setItem(CMP_BATCH_KEY, JSON.stringify(caseModal.batches.slice(-20)));
        }
        if (val(caseModal.round) && !caseModal.rounds.includes(val(caseModal.round))) {
          caseModal.rounds.push(val(caseModal.round));
          localStorage.setItem(CMP_ROUND_KEY, JSON.stringify(caseModal.rounds.slice(-20)));
        }
      } catch (e) {}
      if (caseModal.resolve) caseModal.resolve({ batch: val(caseModal.batch), round: val(caseModal.round) });
      caseModal.resolve = null;
    }
    function onCaseCancel() { caseModal.open = false; if (caseModal.resolve) caseModal.resolve(null); caseModal.resolve = null; }
    // 配置选择/搜索
    const cfgQuery = ref(""); const cfgResults = ref([]); const cfgFiles = ref([]);
    const saved = reactive({ open: false, nickname: "", files: [], viewing: "", content: "" });

    async function searchConfigs() {
      try {
        const r = await api("/api/configs?q=" + encodeURIComponent(cfgQuery.value));
        cfgResults.value = r.configs;
      } catch (e) {}
    }
    function pickConfig(c) {
      form.nickname = c.nickname || "";
      form.file_glob = c.file_glob || "*";
      form.key_seq = seqToStr(c.key_columns);
      form.omit_seq = seqToStr(c.omit_columns);
      form.pri_seq = c.pri_seq || "";
      form.addmod = c.addmod || "";
      // 条件对比组：随配置载入（rules 子规则形状），提交/保存内联透传（否则内联重建的配置行丢失 [] 段）
      form.cond_groups = condDefsToGroups(c.cond_defs);
      if (c.delimiter) form.delimiter = c.delimiter;
      form.column_names = c.column_names || [];   // 携带列名映射
      form.config_text = "";
      const named = (c.column_names && c.column_names.length) ? "（含 " + c.column_names.length + " 个列名）" : "";
      toast.value = "已载入配置 " + c.nickname + named; setTimeout(() => toast.value = "", 1800);
    }
    async function loadConfigFiles() {
      try { const r = await api("/api/config-files");
            cfgFiles.value = (r.files || []).map(f => typeof f === "string" ? f : f.name);
            if (!form.batch_config_file && cfgFiles.value.length) form.batch_config_file = cfgFiles.value[0]; } catch (e) {}
    }
    // 对比配置分组（目录对比圈定范围；空 = 全部文本）
    const cmpGroups = ref([]);
    async function loadGroups() {
      try { const r = await api("/api/compare-groups"); cmpGroups.value = r.groups || []; } catch (e) {}
    }
    async function saveConfig() {
      err.value = "";
      if (!form.nickname) { err.value = "保存配置需填写昵称"; return; }
      if (!form.key_seq) { err.value = "保存配置需填写主键序列"; return; }
      try {
        const body = {
          nickname: form.nickname, file_glob: form.file_glob || "*",
          delimiter: form.delimiter, encoding_a: form.encoding_a, encoding_b: form.encoding_b,
          trailer_prefix: form.trailer_prefix,
          key_seq: form.key_seq, omit_seq: form.omit_seq || null, pri_seq: form.pri_seq || null,
          addmod: form.addmod || null,
          // 条件对比组：提交页保存到配置同样透传（与配置管理弹窗一致；rules 数组新形状）
          cond_groups: groupsToPayload(form.cond_groups).length ? groupsToPayload(form.cond_groups) : null,
          column_names: form.column_names && form.column_names.length ? form.column_names : null,
        };
        if (form.replace_rules_text.trim()) body.replace_rules = JSON.parse(form.replace_rules_text);
        const r = await jpost("/api/configs", body);
        saved.open = true; saved.nickname = r.nickname; saved.files = r.files;
        saved.viewing = ""; saved.content = "";
        searchConfigs(); loadConfigFiles();
      } catch (e) { err.value = "保存失败: " + e.message; }
    }
    async function viewSavedFile(name) {
      saved.viewing = name; saved.content = "加载中…";
      try {
        const r = await api("/api/configs/raw?file=" + encodeURIComponent(name));
        saved.content = r.content;
      } catch (e) { saved.content = "读取失败: " + e.message; }
    }

    onMounted(() => { searchConfigs(); loadConfigFiles(); loadGroups(); });

    async function parseConfig() {
      try {
        const r = await jpost("/api/parse-config", { config_text: form.config_text });
        form.nickname = r.nickname; form.file_glob = r.file_glob;
        form.key_seq = r.key_seq; form.omit_seq = r.omit_seq;
        form.cond_groups = condDefsToGroups(r.cond_defs);
        toast.value = "已解析配置串"; setTimeout(() => toast.value = "", 1500);
      } catch (e) { err.value = e.message; }
    }

    async function uploadFiles(ev, target) {
      const files = ev.target.files;
      if (!files.length) return;
      const fd = new FormData();
      for (const f of files) fd.append("files", f);
      const r = await api("/api/upload", { method: "POST", body: fd });
      if (target === "a") uploadsA.value = r.files; else uploadsB.value = r.files;
    }

    function buildPayload() {
      const p = {
        config_text: form.config_text || null,
        nickname: form.nickname || null,
        file_glob: form.file_glob || null,
        delimiter: form.delimiter,
        trailer_prefix: form.trailer_prefix,
        encoding_a: form.encoding_a, encoding_b: form.encoding_b,
        source_a: form.source_a || null, source_b: form.source_b || null,
        key_seq: form.key_seq || null, omit_seq: form.omit_seq || null,
        pri_seq: form.pri_seq || null,
        addmod: form.addmod || null,
        // 条件对比组（内联规则显式透传，仅含有效子规则的组；rules 数组新形状）
        cond_groups: groupsToPayload(form.cond_groups).length ? groupsToPayload(form.cond_groups) : null,
        column_names: (form.column_names && form.column_names.length) ? form.column_names : null,
        label: form.label || null,
        kind: props.ctis ? "ctis" : null,
      };
      if (form.replace_rules_text.trim()) {
        try { p.replace_rules = JSON.parse(form.replace_rules_text); }
        catch (e) { throw new Error("替换规则 JSON 解析失败: " + e.message); }
      }
      if (form.mode === "paths") { p.pairs = [{ a: form.path_a, b: form.path_b }]; }
      else {
        const n = Math.min(uploadsA.value.length, uploadsB.value.length);
        if (!n) throw new Error("请先上传 A、B 文件");
        p.pairs = [];
        for (let i = 0; i < n; i++) p.pairs.push({ a: uploadsA.value[i].path, b: uploadsB.value[i].path });
      }
      return p;
    }

    async function submit() {
      err.value = ""; busy.value = true;
      try {
        if (form.mode === "dirs") {
          // 对比批次/轮次输入框（可留空）：确认后才继续拉起对比任务
          const caseInfo = await openCaseModal();
          if (caseInfo === null) { busy.value = false; return; }
          // 目录对比 → 批次：选配置文件(多规则) 或 用下方内联单规则
          const p = { dir_a: form.dir_a, dir_b: form.dir_b,
                      delimiter: form.delimiter, encoding_a: form.encoding_a, encoding_b: form.encoding_b,
                      source_a: form.source_a || null, source_b: form.source_b || null,
                      label: form.label || null,
                      kind: props.ctis ? "ctis" : null,
                      cmp_batch: caseInfo.batch || null, cmp_round: caseInfo.round || null };
          if (form.batch_group) p.group = form.batch_group;
          if (form.batch_config_file === "__all__") p.use_all = true;   // 全部生效配置(current.conf)
          else if (form.batch_config_file) p.config_file = form.batch_config_file;
          else {
            p.nickname = form.nickname || null; p.file_glob = form.file_glob || "*";
            p.key_seq = form.key_seq || null; p.omit_seq = form.omit_seq || null;
            p.pri_seq = form.pri_seq || null;
            p.addmod = form.addmod || null;
            // 条件对比组：按昵称内联提交时透传（use_all/配置文件路径读配置文件原文，天然携带）
            const cg = groupsToPayload(form.cond_groups);
            if (cg.length) p.cond_groups = cg;
            if (!form.key_seq) throw new Error("请填写主键序列（或选择「全部配置」/一个配置文件）");
          }
          // 需求①秒提：不再提交前同步预扫描（此前 /api/batch-preview 全量扫目录是提交卡顿主因）——
          // 提交立即返回批次并跳转结果页，作业随后台扫描逐渐入队；规则含 ADDMOD 的文本作业挂起，
          // 批次页弹出增量条件对话框（稍后填写/放弃增量），不涉及增量的文本先行对比
          showBusy("正在提交对比批次…");
          try {
            const r = await jpost("/api/batch-compare", p);
            emit("batched", r.batch_id);
          } finally { hideBusy(); }
        } else {
          const p = buildPayload();
          // 增量对比（ADDMOD）：内联规则声明了 ADDMOD 即弹条件模态框（每文件对一行）
          if (form.addmod && form.addmod.trim()) {
            const fields = form.addmod.split(",").map(s => parseInt(s.trim(), 10)).filter(n => n >= 1);
            const base = (form.path_a || (uploadsA.value[0] && uploadsA.value[0].path) || "").split(/[\\/]/).pop();
            const rows = p.pairs.map(pr => ({
              nickname: form.nickname || "JOB",
              file_name: (pr.a || "").split(/[\\/]/).pop() || base,
              addmod: fields,
            }));
            const conds = await openIncrModal(rows);
            if (conds === null) { busy.value = false; return; }
            p.incr_conds = conds;
          }
          const r = await jpost("/api/compare", p);
          emit("submitted", r.job_ids);
        }
      } catch (e) { err.value = e.message; }
      finally { busy.value = false; }
    }

    return { form, uploadsA, uploadsB, busy, err, toast, parseConfig, uploadFiles, submit,
             incrModal, onIncrConfirm, onIncrCancel,
             caseModal, onCaseConfirm, onCaseCancel,
             cfgQuery, cfgResults, cfgFiles, cmpGroups, saved, searchConfigs, pickConfig, saveConfig, viewSavedFile };
  },
  template: `
  <div>
    <PageHeader :title="ctis ? 'CTIS 对比' : '新建对比'"
                :sub="ctis ? 'CTIS 专用文本对比（配置来源于系统共用配置库）；目录批量 / 指定路径，支持压缩文件预解压与 PRISEQ 优先级'
                           : '目录对比生成批次（多文件）；指定路径 / 上传文件生成单文件作业'" />
    <div class="card">
      <div class="card-head">① 📁 选择对比来源</div>
      <div class="card-body">
        <div class="seg" style="margin-bottom:16px;">
          <button :class="form.mode==='dirs'?'active':''" @click="form.mode='dirs'">目录对比（批量）</button>
          <button :class="form.mode==='paths'?'active':''" @click="form.mode='paths'">指定文件路径</button>
          <button v-if="!ctis" :class="form.mode==='uploads'?'active':''" @click="form.mode='uploads'">上传文件</button>
        </div>

        <div v-if="form.mode==='dirs'">
          <div class="form-grid">
            <div class="field mono"><label>A 目录（旧/IBM）</label><input v-model="form.dir_a" placeholder="O:\\CodeRepos\\v01\\bocso" /></div>
            <div class="field mono"><label>B 目录（新/X86）</label><input v-model="form.dir_b" placeholder="O:\\CodeRepos\\v01\\bocsoxc" /></div>
            <div class="field"><label>对比配置文件（多规则，可选）</label>
              <select v-model="form.batch_config_file">
                <option value="__all__">全部配置（current.conf 生效，含修改，推荐）</option>
                <option v-if="!ctis" value="">（不选 = 用下方单规则）</option>
                <option v-for="f in cfgFiles" :key="f" :value="f">{{ f }}</option>
              </select></div>
            <div class="field"><label>对比配置分组（圈定范围，可选）</label>
              <select v-model="form.batch_group">
                <option value="">不分组（对比目录下全部文本）</option>
                <option v-for="g in cmpGroups" :key="g.name" :value="g.name">{{ g.name }}（{{ g.count }} 个文本）</option>
              </select></div>
          </div>
          <p class="hint" style="margin-top:10px;">目录对比将生成<b>批次</b>：选配置文件则按其多条规则的通配名匹配并同名配对；不选则用下方单条配置。选择<b>对比配置分组</b>后仅对比分组成员（配置昵称）命中的文本，名单外文本不读取不操作；不分组 = 全部。无匹配规则的文件不对比，会在批次里列出。目录内的 <code>*.gz</code> 压缩文件（含日期后缀）会先解压再参与匹配对比。分组可在「配置管理」页维护或 Excel 导入。</p>
        </div>
        <div v-else-if="form.mode==='paths'" class="form-grid">
          <div class="field mono"><label>A 文件路径</label><input v-model="form.path_a" /></div>
          <div class="field mono"><label>B 文件路径</label><input v-model="form.path_b" /></div>
        </div>
        <div v-else class="form-grid">
          <div class="field"><label>上传 A 文件</label><input type="file" multiple @change="e=>uploadFiles(e,'a')" />
            <span class="hint">{{ uploadsA.length }} 个已上传</span></div>
          <div class="field"><label>上传 B 文件（与 A 按顺序配对）</label><input type="file" multiple @change="e=>uploadFiles(e,'b')" />
            <span class="hint">{{ uploadsB.length }} 个已上传</span></div>
        </div>

        <!-- 自定义来源名称：贯穿结果页/列表/导出所有原显示 A/B 之处；所有模式均可填 -->
        <div class="form-grid" style="margin-top:14px;">
          <div class="field"><label>A 来源名称（替代“A”显示，默认 A）</label><input v-model="form.source_a" placeholder="如 旧系统/IBM" /></div>
          <div class="field"><label>B 来源名称（替代“B”显示，默认 B）</label><input v-model="form.source_b" placeholder="如 新系统/X86" /></div>
        </div>
        <p class="hint" style="margin-top:8px;">来源名称会显示在结果页概览、左右表头、作业/批次列表的缺失明细及 Excel 导出来源列，便于识别两个对比源。</p>
      </div>
    </div>

    <!-- 配置选择/搜索 -->
    <div class="card">
      <div class="card-head">② 🔎 选择已有配置（按昵称/通配名搜索）</div>
      <div class="card-body">
        <div class="field"><input v-model="cfgQuery" @input="searchConfigs" placeholder="输入昵称关键字搜索，如 INCT" /></div>
        <div class="cfg-results" v-if="cfgResults.length">
          <div class="cfg-item" v-for="c in cfgResults" :key="c.nickname + c._source" @click="pickConfig(c)">
            <span class="nick">{{ c.nickname }}</span>
            <span class="glob mono">{{ c.file_glob }}</span>
            <span class="src">来源 {{ c._source }} · 主键 {{ c.key_columns.map(i=>i+1).join('/') }}</span>
          </div>
        </div>
        <div class="empty" v-else style="padding:10px;">未找到匹配配置，可在下方手动输入并保存</div>
      </div>
    </div>

    <div class="card" v-show="!ctis && !(form.mode==='dirs' && form.batch_config_file)">
      <div class="card-head">③ ⚙️ 对比配置{{ form.mode==='dirs' ? '（目录对比的单规则）' : '' }}</div>
      <div class="card-body">
        <div class="field mono" style="margin-bottom:14px;">
          <label>配置串（昵称:通配名:KEYSEQ=…:OMITSEQ=…）</label>
          <textarea v-model="form.config_text" rows="2" placeholder="可粘贴配置串，点下方解析"></textarea>
          <div class="btn-row" style="margin-top:8px;"><button class="btn ghost" @click="parseConfig">解析填充下方字段</button></div>
        </div>
        <div class="form-grid">
          <div class="field"><label>昵称</label><input v-model="form.nickname" /></div>
          <div class="field mono"><label>分隔符</label><input v-model="form.delimiter" /></div>
          <SeqField label="主键序列 KEYSEQ (1-based, 如 3/4/5)" v-model="form.key_seq" :column-names="form.column_names" placeholder="如 3/4/5" />
          <SeqField label="跳过序列 OMITSEQ" v-model="form.omit_seq" :column-names="form.column_names" placeholder="如 1/2/10" />
          <div class="field"><label>A 编码</label>
            <select v-model="form.encoding_a"><option v-for="e in encodings" :key="e" :value="e">{{ e }}</option></select></div>
          <div class="field"><label>B 编码</label>
            <select v-model="form.encoding_b"><option v-for="e in encodings" :key="e" :value="e">{{ e }}</option></select></div>
          <div class="field mono"><label>尾部前缀</label><input v-model="form.trailer_prefix" /></div>
          <div class="field"><label>对比优先级 PRISEQ（1 最高）</label>
            <select v-model="form.pri_seq">
              <option value="">默认（5）</option>
              <option v-for="n in [1,2,3,4,5]" :key="n" :value="String(n)">{{ n }}</option>
            </select></div>
          <div class="field mono"><label>增量过滤 ADDMOD（1-based 栏位，逗号分隔）</label>
            <input v-model="form.addmod" placeholder="如 2,5；留空 = 全量对比" /></div>
        </div>
        <div class="field mono" style="margin-top:14px;">
          <label>按列正则替换（可选，JSON：{"6": [["\\\\s",""]]}，列为 1-based）</label>
          <textarea v-model="form.replace_rules_text" rows="2" placeholder='留空则不替换'></textarea>
        </div>
        <div class="btn-row">
          <button class="btn ghost" @click="saveConfig">保存为配置（写入 current.conf）</button>
        </div>
      </div>
    </div>

    <div class="card"><div class="card-head">④ 🚀 提交</div><div class="card-body">
      <label class="field" style="display:block;margin-bottom:10px;">
        <span>标签（可选，标注本次对比目的/来源）</span>
        <input v-model="form.label" placeholder="如：月结对账-生产环境" style="width:100%;" />
      </label>
      <div class="error-box" v-if="err">{{ err }}</div>
      <div class="btn-row">
        <button class="btn" @click="submit" :disabled="busy">{{ busy ? '提交中…' : (form.mode==='dirs' ? '开始目录对比（批次）' : '开始对比') }}</button>
      </div>
    </div></div>
    <div class="toast" v-if="toast">{{ toast }}</div>

    <!-- 增量条件模态框（ADDMOD 提交前确认） -->
    <IncrCondModal v-if="incrModal.open" :rows="incrModal.rows"
                   @confirm="onIncrConfirm" @cancel="onIncrCancel" />

    <!-- 对比批次/轮次输入框（目录对比确认前弹出；可留空，下拉可输可选） -->
    <div class="modal-mask" v-if="caseModal.open" @click.self="onCaseCancel">
      <div class="modal" role="dialog" aria-modal="true" style="max-width:440px;">
        <div class="modal-head">📋 对比批次与轮次
          <button class="modal-x" @click="onCaseCancel" title="取消" aria-label="关闭">✕</button></div>
        <div class="modal-body">
          <p class="hint" style="margin-top:0;">指定本次对比的<b>批次</b>与<b>轮次</b>（可留空不填），确认后开始对比。取值将随批次记录并显示在批次详情，同时写入每个文本差异导出的采集对比案例 Excel（批次/轮次列）。</p>
          <div class="field"><label>对比批次</label>
            <input v-model="caseModal.batch" list="td-cmp-batch-opts" placeholder="如 P2703 / P2711，可输入新批次" />
            <datalist id="td-cmp-batch-opts">
              <option v-for="b in caseModal.batches" :key="b" :value="b" />
            </datalist>
          </div>
          <div class="field"><label>轮次</label>
            <input v-model="caseModal.round" list="td-cmp-round-opts" placeholder="如 1~4，可输入新轮次" />
            <datalist id="td-cmp-round-opts">
              <option v-for="r in caseModal.rounds" :key="r" :value="r" />
            </datalist>
          </div>
        </div>
        <div class="modal-foot">
          <button class="btn ghost" @click="onCaseCancel">取消</button>
          <button class="btn primary" @click="onCaseConfirm">确认并开始对比</button>
        </div>
      </div>
    </div>

    <!-- 保存成功弹框：列出已写入文件，可点击查看 -->
    <div class="modal-mask" v-if="saved.open" @click.self="saved.open=false">
      <div class="modal">
        <div class="modal-head">✅ 配置「{{ saved.nickname }}」已保存
          <button class="modal-x" @click="saved.open=false" title="关闭" aria-label="关闭">✕</button></div>
        <div class="modal-body">
          <p>已写入以下文件（点击查看内容）：</p>
          <div class="saved-files">
            <button class="mini-btn" v-for="f in saved.files" :key="f"
                    :class="{active: saved.viewing===f}" @click="viewSavedFile(f)">{{ f }}</button>
          </div>
          <pre class="saved-content" v-if="saved.viewing">{{ saved.content }}</pre>
        </div>
        <div class="modal-foot"><button class="btn" @click="saved.open=false">关闭</button></div>
      </div>
    </div>
  </div>`,
};

/* ---------- 作业列表（批次条目 + 独立作业，均可搜索过滤） ---------- */
const JobList = {
  emits: ["open", "open-batch", "open-split", "open-report-batch", "open-custom-batch", "open-textline-batch"],
  setup(props, { emit }) {
    const batches = ref([]); const standalone = ref([]); const splitJobs = ref([]);
    const q = ref("");
    let timer = null; let stopped = false;
    // 多选删除：选中的作业/批次 id 集合
    const selJobs = reactive(new Set());
    const selBatches = reactive(new Set());
    const selVer = ref(0);   // 触发 Set 变更的响应式刷新
    const bumpSel = () => { selVer.value++; };
    async function load() {
      try {
        const r = await api("/api/joblist");
        batches.value = r.batches; standalone.value = r.standalone;
        splitJobs.value = r.split_jobs || [];
        // 清理已不存在的选中项
        const jids = new Set(standalone.value.map(j => j.job_id));
        const bids = new Set(batches.value.map(b => b.batch.batch_id));
        [...selJobs].forEach(id => { if (!jids.has(id)) selJobs.delete(id); });
        [...selBatches].forEach(id => { if (!bids.has(id)) selBatches.delete(id); });
        bumpSel();
      } catch (e) {}
      if (!stopped) timer = setTimeout(load, 2000);
    }
    onMounted(load);

    const ql = computed(() => q.value.trim().toLowerCase());
    const fBatches = computed(() => !ql.value ? batches.value : batches.value.filter(b =>
      (b.batch.batch_id + " " + b.batch.dir_a + " " + b.batch.dir_b + " " + b.batch.config_source
       + " " + (b.batch.label || "")).toLowerCase().includes(ql.value)));
    // 报表对比批次：徽标区分 + 点击进报表批次视图；自定义格式对比批次同理；普通文本比对批次同理；CTIS 批次走普通文件批次视图
    const isReport = (b) => (b.batch || {}).batch_type === "report";
    const isCustom = (b) => (b.batch || {}).batch_type === "custom";
    const isTextLine = (b) => (b.batch || {}).batch_type === "textline";
    const isCtis = (b) => (b.batch || {}).batch_type === "ctis";
    const openBatchEntry = (b) => emit(isReport(b) ? "open-report-batch"
        : isCustom(b) ? "open-custom-batch" : isTextLine(b) ? "open-textline-batch" : "open-batch", b.batch.batch_id);
    // 需求：报表对比结果在结果界面独立成卡，与文件/段对比一并查看；from 标记让返回键回到本页
    const fReportBatches = computed(() => fBatches.value.filter(isReport));
    const fFileBatches = computed(() => fBatches.value.filter(b => !isReport(b)));
    const openReportBatchFromList = (b) => emit("open-report-batch", b.batch.batch_id, "jobs");
    const fJobs = computed(() => !ql.value ? standalone.value : standalone.value.filter(j =>
      (j.job_id + " " + (j.file_a || "") + " " + (j.file_b || "")).toLowerCase().includes(ql.value)));

    async function act(url, method, confirmMsg) {
      if (confirmMsg && !(await askConfirm(confirmMsg, { danger: true }))) return;
      try { await api(url, { method: method || "POST" }); await load(); }
      catch (e) { notify(e.message, "error"); }
    }
    const lockJob = (id) => act("/api/jobs/" + id + "/lock");
    const unlockJob = (id) => act("/api/jobs/" + id + "/unlock");
    const delJob = (id) => act("/api/jobs/" + id, "DELETE", "确认删除该作业？");
    const lockBatch = (id) => act("/api/batches/" + id + "/lock");
    const unlockBatch = (id) => act("/api/batches/" + id + "/unlock");
    const delBatch = (id) => act("/api/batches/" + id, "DELETE", "确认删除整个批次及其所有子作业？");

    // 标签就地编辑：prompt 输入，留空即清除
    async function editLabel(url, current) {
      const v = await askInput({ title: "设置标签", message: "留空即清除该作业/批次的标签", value: current || "", placeholder: "标签内容" });
      if (v === null) return;   // 取消
      try { await jpost(url, { label: v }); await load(); }
      catch (e) { notify(e.message, "error"); }
    }
    const editJobLabel = (j) => editLabel("/api/jobs/" + j.job_id + "/label", j.label);
    const editBatchLabel = (b) => editLabel("/api/batches/" + b.batch.batch_id + "/label", b.batch.label);

    // ---- 文本拆分作业 ----
    const fSplit = computed(() => !ql.value ? splitJobs.value : splitJobs.value.filter(s =>
      (s.job_id + " " + (s.label || "")).toLowerCase().includes(ql.value)));
    const delSplit = (id) => act("/api/split-jobs/" + id, "DELETE", "确认删除该拆分作业？");
    const editSplitLabel = (s) => editLabel("/api/split-jobs/" + s.job_id + "/label", s.label);
    function splitGroupsText(s) {
      const a = ((s.summary || {}).a || {}).groups || [];
      return a.map(g => g.name + ":" + g.count).join(" · ");
    }

    // ---- 多选 ----
    const toggleJob = (id) => { selJobs.has(id) ? selJobs.delete(id) : selJobs.add(id); bumpSel(); };    const toggleBatch = (id) => { selBatches.has(id) ? selBatches.delete(id) : selBatches.add(id); bumpSel(); };
    const isJobSel = (id) => (selVer.value, selJobs.has(id));
    const isBatchSel = (id) => (selVer.value, selBatches.has(id));
    const selCount = computed(() => (selVer.value, selJobs.size + selBatches.size));
    const allJobsSel = computed(() => (selVer.value, fJobs.value.length > 0 && fJobs.value.every(j => selJobs.has(j.job_id))));
    const allBatchesSel = computed(() => (selVer.value, fFileBatches.value.length > 0 && fFileBatches.value.every(b => selBatches.has(b.batch.batch_id))));
    function toggleAllJobs() {
      if (allJobsSel.value) fJobs.value.forEach(j => selJobs.delete(j.job_id));
      else fJobs.value.forEach(j => selJobs.add(j.job_id));
      bumpSel();
    }
    function toggleAllBatches() {
      if (allBatchesSel.value) fFileBatches.value.forEach(b => selBatches.delete(b.batch.batch_id));
      else fFileBatches.value.forEach(b => selBatches.add(b.batch.batch_id));
      bumpSel();
    }
    function clearSel() { selJobs.clear(); selBatches.clear(); bumpSel(); }
    async function bulkDelete() {
      if (!selCount.value) return;
      if (!(await askConfirm("确认删除选中的 " + selBatches.size + " 个批次（含其所有子作业）与 " + selJobs.size + " 个单文件作业？锁定项将被跳过。", { danger: true }))) return;
      try {
        const r = await jpost("/api/jobs/bulk-delete", { job_ids: [...selJobs], batch_ids: [...selBatches] });
        clearSel();
        await load();
        let msg = "已删除 " + r.deleted_batches + " 个批次、" + r.deleted_jobs + " 个作业";
        if (r.locked && r.locked.length) msg += "；跳过锁定项 " + r.locked.length + " 个（请先解锁）";
        notify(msg);
      } catch (e) { notify("批量删除失败: " + e.message, "error"); }
    }

    // ---- 分页 lazy load（默认 50/页）：超多条目下只渲染当前页 ----
    const pgReport = usePager(() => fReportBatches.value, 50);
    const pgFile = usePager(() => fFileBatches.value, 50);
    const pgJobs = usePager(() => fJobs.value, 50);
    const pgSplit = usePager(() => fSplit.value, 50);
    watch(q, () => { pgReport.reset(); pgFile.reset(); pgJobs.reset(); pgSplit.reset(); });

    return { batches, standalone, splitJobs, q, fBatches, fFileBatches, fReportBatches, fJobs, fSplit,
             pgReport, pgFile, pgJobs, pgSplit,
             fmtTime, srcA, srcB, gradeOf,
             isReport, isCustom, isCtis, isTextLine, openBatchEntry, openReportBatchFromList,
             open: (id) => emit("open", id), openBatch: (id) => emit("open-batch", id),
             openSplit: (id) => emit("open-split", id),
             lockJob, unlockJob, delJob, lockBatch, unlockBatch, delBatch,
             editJobLabel, editBatchLabel, delSplit, editSplitLabel, splitGroupsText,
             toggleJob, toggleBatch, isJobSel, isBatchSel, selCount,
             allJobsSel, allBatchesSel, toggleAllJobs, toggleAllBatches, clearSel, bulkDelete };
  },
  template: `
  <div>
    <PageHeader title="作业列表" sub="批次 / 报表对比 / 单文件作业 / 文本拆分作业统一入口，点击行查看详情" />
    <div class="card">
      <div class="toolbar">
        <input class="search-input" v-model="q" placeholder="🔎 搜索作业/批次（按 ID、目录、文件路径）" />
        <span class="toolbar-count">批次 {{ fFileBatches.length }} · 报表对比 {{ fReportBatches.length }} · 单文件作业 {{ fJobs.length }}<template v-if="fSplit.length"> · 拆分 {{ fSplit.length }}</template></span>
      </div>
    </div>

    <!-- 多选批量删除工具条 -->
    <div class="bulk-bar" v-if="selCount">
      <span>已选 <b>{{ selCount }}</b> 项</span>
      <button class="btn ghost" @click="clearSel">清除选择</button>
      <button class="btn danger" @click="bulkDelete">🗑 批量删除选中项</button>
    </div>

    <div class="card" v-if="fReportBatches.length">
      <div class="card-head">🧾 报表对比结果（点击进入查看各报表）
        <div class="head-actions">
          <ListPager :page="pgReport.page" :pages="pgReport.pages" :total="pgReport.total" :size="pgReport.size"
                     @go="pgReport.go" @resize="pgReport.resize" />
        </div>
      </div>      <div>
        <div class="job-row batch-row" v-for="b in pgReport.paged" :key="b.batch.batch_id" @click="openReportBatchFromList(b)">
          <span class="nick-badge" title="报表对比批次">🧾 报表</span>
          <span class="jid">{{ b.batch.batch_id }}</span>
          <span class="badge-status" :class="b.status">{{ b.status }}</span>
          <span class="files">{{ b.batch.dir_a }} ↔ {{ b.batch.dir_b }}</span>
          <span class="group-badge" v-if="b.batch.label" :title="b.batch.label">🏷 {{ b.batch.label }}</span>
          <span class="meta-time">{{ fmtTime(b.batch.created_at) }}</span>
          <span class="count">共 {{ b.total_files }} 报表 · <b style="color:var(--diff-bar)">{{ b.diff_files }}</b> 有差异</span>
          <span class="lock-ico" v-if="b.batch.locked" title="已锁定">🔒</span>
          <span class="row-actions" @click.stop>
            <button class="mini-btn" @click="editBatchLabel(b)">标签</button>
            <button class="mini-btn" v-if="!b.batch.locked" @click="lockBatch(b.batch.batch_id)">锁定</button>
            <button class="mini-btn" v-else @click="unlockBatch(b.batch.batch_id)">解锁</button>
            <button class="mini-btn danger" @click="delBatch(b.batch.batch_id)">删除</button>
          </span>
        </div>
      </div>
    </div>

    <div class="card" v-if="fFileBatches.length">
      <div class="card-head">📦 批量对比批次（点击进入查看各文件）
        <div class="head-actions">
          <label class="sel-all" @click.stop><input type="checkbox" :checked="allBatchesSel" @change="toggleAllBatches" /> 全选批次</label>
          <ListPager :page="pgFile.page" :pages="pgFile.pages" :total="pgFile.total" :size="pgFile.size"
                     @go="pgFile.go" @resize="pgFile.resize" />
        </div>
      </div>      <div>
        <div class="job-row batch-row" :class="{ selected: isBatchSel(b.batch.batch_id) }" v-for="b in pgFile.paged" :key="b.batch.batch_id" @click="openBatchEntry(b)">
          <input class="row-check" type="checkbox" :checked="isBatchSel(b.batch.batch_id)" @click.stop="toggleBatch(b.batch.batch_id)" />
          <span class="nick-badge" v-if="isCtis(b)" title="CTIS 文本对比批次">🔀 CTIS</span>
          <span class="nick-badge" v-else-if="isCustom(b)" title="自定义格式对比批次">📐 段对比</span>
          <span class="nick-badge" v-else-if="isTextLine(b)" title="普通文本比对批次">📄 整行比对</span>
          <span class="jid">{{ b.batch.batch_id }}</span>
          <span class="badge-status" :class="b.status">{{ b.status }}</span>
          <span class="files">{{ b.batch.dir_a }} ↔ {{ b.batch.dir_b }}</span>
          <span class="group-badge" v-if="b.batch.label" :title="b.batch.label">🏷 {{ b.batch.label }}</span>
          <span class="meta-time">{{ fmtTime(b.batch.created_at) }}</span>
          <span class="count">共 {{ b.total_files }} 文件 · <b style="color:var(--diff-bar)">{{ b.diff_files }}</b> 有差异 · {{ b.no_rule_count }} 无规则</span>
          <span class="lock-ico" v-if="b.batch.locked" title="已锁定">🔒</span>
          <span class="row-actions" @click.stop>
            <button class="mini-btn" @click="editBatchLabel(b)">标签</button>
            <button class="mini-btn" v-if="!b.batch.locked" @click="lockBatch(b.batch.batch_id)">锁定</button>
            <button class="mini-btn" v-else @click="unlockBatch(b.batch.batch_id)">解锁</button>
            <button class="mini-btn danger" @click="delBatch(b.batch.batch_id)">删除</button>
          </span>
        </div>
      </div>
    </div>

    <div class="card">
      <div class="card-head">🗂️ 单文件对比作业
        <div class="head-actions">
          <label class="sel-all" v-if="fJobs.length" @click.stop><input type="checkbox" :checked="allJobsSel" @change="toggleAllJobs" /> 全选</label>
          <ListPager :page="pgJobs.page" :pages="pgJobs.pages" :total="pgJobs.total" :size="pgJobs.size"
                     @go="pgJobs.go" @resize="pgJobs.resize" />
        </div>
      </div>
      <div>
        <div class="empty" v-if="!fJobs.length">无匹配作业</div>
        <div class="job-row" :class="{ selected: isJobSel(j.job_id) }" v-for="j in pgJobs.paged" :key="j.job_id" @click="open(j.job_id)">
          <input class="row-check" type="checkbox" :checked="isJobSel(j.job_id)" @click.stop="toggleJob(j.job_id)" />
          <span class="jid">{{ j.job_id }}</span>
          <span class="group-badge" v-if="(j.config||{}).group">{{ j.config.group }}</span>
          <span class="badge-status" :class="j.status">{{ j.status }}</span><span v-if="j.incr_state" class="badge-incr" :class="{ 'incr-empty': j.incr_state === '增量-空文本' }" title="增量过滤（ADDMOD）已生效">⤴ {{ j.incr_state }}</span><span v-if="j.key_warning" class="badge-keywarn" title="主键配置在新旧文本中存在重复键，无法唯一定位记录，该对比配置需要重检">⚠ 主键重复·配置需重检</span>
          <span class="files">{{ j.file_a }} ↔ {{ j.file_b }}</span>
          <span class="group-badge" v-if="j.label" :title="j.label">🏷 {{ j.label }}</span>
          <span class="meta-time">{{ fmtTime(j.created_at) }}</span>
          <span v-if="j.summary" class="badge-grade" :class="gradeOf(j.summary).cls" :title="'状态情况：数量差 ' + gradeOf(j.summary).diff + '（偏离 ' + gradeOf(j.summary).pct + '%）'">{{ gradeOf(j.summary).label }}</span>
          <span v-if="j.summary" class="count">匹配 {{ j.summary.equal }} · 差异 <b style="color:var(--diff-bar)">{{ j.summary.diff }}</b> · <span :style="j.summary.only_a + j.summary.only_b > 0 ? 'color:var(--diff-text);font-weight:700;' : ''">缺失 {{ j.summary.only_a + j.summary.only_b }}（{{ srcA(j.config) }}有{{ srcB(j.config) }}无 {{ j.summary.only_a }} / {{ srcB(j.config) }}有{{ srcA(j.config) }}无 {{ j.summary.only_b }}）</span></span>
          <span class="lock-ico" v-if="j.locked" title="已锁定">🔒</span>
          <span class="row-actions" @click.stop>
            <button class="mini-btn" @click="editJobLabel(j)">标签</button>
            <button class="mini-btn" v-if="!j.locked" @click="lockJob(j.job_id)">锁定</button>
            <button class="mini-btn" v-else @click="unlockJob(j.job_id)">解锁</button>
            <button class="mini-btn danger" @click="delJob(j.job_id)">删除</button>
          </span>
        </div>
      </div>
    </div>

    <div class="card" v-if="fSplit.length">
      <div class="card-head">🪓 文本拆分作业
        <div class="head-actions">
          <ListPager :page="pgSplit.page" :pages="pgSplit.pages" :total="pgSplit.total" :size="pgSplit.size"
                     @go="pgSplit.go" @resize="pgSplit.resize" />
        </div>
      </div>
      <div>
        <div class="job-row" v-for="s in pgSplit.paged" :key="s.job_id" @click="openSplit(s.job_id)">
          <span class="jid">{{ s.job_id }}</span>
          <span class="badge-status" :class="s.status">{{ s.status }}</span>
          <span class="group-badge" v-if="s.label" :title="s.label">🏷 {{ s.label }}</span>
          <span class="meta-time">{{ fmtTime(s.created_at) }}</span>
          <span class="count" v-if="s.summary">{{ splitGroupsText(s) }}</span>
          <span class="row-actions" @click.stop>
            <button class="mini-btn" @click="editSplitLabel(s)">标签</button>
            <button class="mini-btn danger" @click="delSplit(s.job_id)">删除</button>
          </span>
        </div>
      </div>
    </div>
  </div>`,
};

/* ---------- 批次详情（二级页：路径+概况 + 可搜索的文件列表） ---------- */
const BatchView = {
  components: { IncrCondModal },
  props: ["batchId"],
  emits: ["open", "back", "summary"],
  setup(props, { emit }) {
    const ov = ref(null); const q = ref(""); let timer = null; let stopped = false;
    const starFilter = ref("all");   // all | starred | unstarred
    async function load() {
      try { ov.value = await api("/api/batches/" + props.batchId); } catch (e) {}
      if (!stopped && ov.value && ov.value.status !== "done") timer = setTimeout(load, 1500);
    }
    onMounted(load);
    function baseName(p) { return (p || "").split(/[\\/]/).pop(); }
    const allChildren = computed(() => (ov.value ? ov.value.children : []));
    // 批次内所有子作业共用同一来源名（批量发起时统一透传），取首个子作业的配置即可
    const sourceA = computed(() => srcA(allChildren.value[0] && allChildren.value[0].config));
    const sourceB = computed(() => srcB(allChildren.value[0] && allChildren.value[0].config));
    const starCounts = computed(() => {
      const list = allChildren.value;
      const starred = list.filter(c => c.starred).length;
      return { total: list.length, starred, unstarred: list.length - starred };
    });
    const nickOf = (c) => ((c.config || {}).nickname || "");
    const groupOf = (c) => ((c.config || {}).group || "");
    const groupFilter = ref("");   // "" = 全部组
    // 批次内出现的归属组（去重、含数量），供下拉筛选
    const groupOptions = computed(() => {
      const m = {};
      allChildren.value.forEach(c => { const g = groupOf(c); if (g) m[g] = (m[g] || 0) + 1; });
      return Object.keys(m).sort().map(g => ({ name: g, count: m[g] }));
    });
    const children = computed(() => {
      const ql = q.value.trim().toLowerCase();
      let list = allChildren.value;
      if (groupFilter.value) list = list.filter(c => groupOf(c) === groupFilter.value);
      if (starFilter.value === "starred") list = list.filter(c => c.starred);
      else if (starFilter.value === "unstarred") list = list.filter(c => !c.starred);
      // 支持按昵称 / 文件名 / 归属组模糊搜索
      return !ql ? list : list.filter(c =>
        nickOf(c).toLowerCase().includes(ql) || baseName(c.file_a).toLowerCase().includes(ql)
        || groupOf(c).toLowerCase().includes(ql));
    });
    // 子作业分页 lazy load（默认 100/页）：超大批次只渲染当前页
    const pgChildren = usePager(() => children.value, 100);
    watch([q, groupFilter, starFilter], () => pgChildren.reset());
    async function toggleStar(c) {
      try {
        await api("/api/jobs/" + c.job_id + (c.starred ? "/unstar" : "/star"), { method: "POST" });
        c.starred = !c.starred;   // 本地即时反映，避免等待下次轮询
      } catch (e) { notify("标记失败: " + e.message, "error"); }
    }
    // 失败子作业重试：failed/stopped → pending 重新入队；现有轮询会把状态刷成 running
    async function retryChild(c) {
      try {
        await jpost("/api/jobs/" + c.job_id + "/retry", {});
        c.status = "pending";
        notify("已重新提交执行");
        load();
      } catch (e) { notify(e.message, "error"); }
    }
    // 导出明细 Excel（Sheet1 对比总览：数量+配置；Sheet2 差异栏位）：随当前归属组筛选导出
    const exportHref = computed(() => "/api/batches/" + (ov.value ? ov.value.batch.batch_id : "")
      + "/export-detail" + (groupFilter.value ? "?group=" + encodeURIComponent(groupFilter.value) : ""));
    // 打包下载：批次内每表的全量导出 Excel（zip）；已选归属组时只导该组（与导出明细一致）
    const exportAllHref = computed(() => "/api/batches/"
      + (ov.value ? ov.value.batch.batch_id : "") + "/export-all"
      + (groupFilter.value ? "?group=" + encodeURIComponent(groupFilter.value) : ""));
    async function editLabel() {
      const cur = (ov.value && ov.value.batch && ov.value.batch.label) || "";
      const v = await askInput({ title: "设置批次标签", message: "留空即清除标签", value: cur, placeholder: "标签内容" });
      if (v === null) return;
      try { await jpost("/api/batches/" + props.batchId + "/label", { label: v });
            if (ov.value && ov.value.batch) ov.value.batch.label = v; }
      catch (e) { notify(e.message, "error"); }
    }
    // 需求①增量后置：ADDMOD 文本作业挂起待条件——轮询发现 addmod_pending 后自动弹增量对话框
    // （每批次只自动弹一次）；取消时按 Q12=C 分流：稍后填写（横幅常驻可重开）/ 放弃增量直接对比
    const incrModal = reactive({ open: false, rows: [] });
    const incrDismissed = ref(false);
    const incrAutoOpened = ref(false);
    const incrPending = computed(() => (ov.value && ov.value.addmod_pending) || []);
    watch(incrPending, (list) => {
      if (list.length && !incrAutoOpened.value && !incrDismissed.value) {
        incrAutoOpened.value = true;
        incrModal.rows = list;
        incrModal.open = true;
      }
    });
    function onIncrConfirm(conds) {
      incrModal.open = false;
      const condsByJob = {};
      incrModal.rows.forEach((r, i) => { condsByJob[r.job_id] = conds[i] || []; });
      jpost("/api/batches/" + props.batchId + "/incr-conds", { conds: condsByJob })
        .then(r => notify("已提交增量条件，" + r.applied + " 个文本开始对比"))
        .catch(e => notify("增量条件提交失败: " + e.message, "error"));
    }
    async function onIncrCancel() {
      incrModal.open = false;
      incrAutoOpened.value = true;
      const pick = await askChoice({
        title: "增量条件未填写",
        message: "仍有 " + incrPending.value.length + " 个文本等待增量条件（ADDMOD）。稍后填写：这些文本保持等待，本页横幅可随时重开；放弃增量：按全量对比立即开跑。",
        choices: [
          { key: "later", label: "⏸ 稍后填写", primary: true },
          { key: "release", label: "▶ 放弃增量直接对比", danger: true },
        ],
      });
      if (pick === "release") {
        try {
          const r = await jpost("/api/batches/" + props.batchId + "/incr-release", {});
          notify("已放弃增量，" + r.released + " 个文本开始对比");
        } catch (e) { notify(e.message, "error"); }
      } else if (pick === "later") {
        incrDismissed.value = true;
      }
    }
    return { ov, q, children, pgChildren, baseName, nickOf, groupOf, fmtTime, srcA, srcB, sourceA, sourceB, gradeOf,
             starFilter, starCounts, toggleStar, retryChild, groupFilter, groupOptions, exportHref, exportAllHref,
             editLabel, incrModal, incrPending, onIncrConfirm, onIncrCancel,
             open: (id) => emit("open", id), goBack: () => emit("back") };
  },
  template: `
  <div v-if="ov">
    <PageHeader back-text="返回作业列表" @back="goBack" title="批量对比批次">
      <template #meta>
        <span class="jid">{{ ov.batch.batch_id }}</span>
        <span class="group-badge" v-if="ov.batch.label" :title="ov.batch.label">🏷 {{ ov.batch.label }}</span>
        <button class="mini-btn" @click="editLabel">{{ ov.batch.label ? '改标签' : '加标签' }}</button>
        <span class="badge-status" :class="ov.status">{{ ov.status }}</span>
      </template>
    </PageHeader>
    <div class="card">
      <div class="card-head">📦 批次概况</div>
      <div class="card-body">
        <div v-if="ov.batch.prepare_state === 'preparing'" class="no-rule preparing" style="margin-top:0;">
          ⏳ 正在配对建档，作业将陆续加入并自动开始对比（本页持续刷新）
        </div>
        <div v-else-if="ov.batch.prepare_state === 'failed'" class="no-rule" style="margin-top:0;">
          ❌ 建档失败：{{ ov.batch.prepare_error || '未知原因' }}
        </div>
        <div v-if="incrPending.length" class="no-rule" style="margin-top:10px;">
          ⏸ {{ incrPending.length }} 个文本待增量条件（ADDMOD），已挂起等待；其余文本正常对比。
          <button class="mini-btn" @click="incrModal.rows = incrPending; incrModal.open = true">填写增量条件</button>
        </div>
        <div class="summary-metrics">
          <div class="metric total"><div class="num">{{ ov.total_files }}</div><div class="lbl">对比文件数{{ ov.batch.prepare_state === 'preparing' ? '（建档中）' : '' }}</div></div>
          <div class="metric diff"><div class="num">{{ ov.diff_files }}</div><div class="lbl">存在差异的文件</div></div>
          <div class="metric"><div class="num">{{ ov.done }}</div><div class="lbl">已完成</div></div>
          <div class="metric only"><div class="num">{{ ov.no_rule_count }}</div><div class="lbl">无规则未对比</div></div>
        </div>
        <div style="margin-top:12px;font-size:12px;color:var(--text-soft);">
          {{ sourceA }}：{{ ov.batch.dir_a }}<br/>{{ sourceB }}：{{ ov.batch.dir_b }}<br/>
          触发时间 {{ fmtTime(ov.batch.created_at) }} · 配置来源 {{ ov.batch.config_source }}<template v-if="ov.batch.group_name"> · 对比范围：分组「{{ ov.batch.group_name }}」</template> · 对比批次 <b>{{ ov.batch.cmp_batch || '—' }}</b> · 轮次 <b>{{ ov.batch.cmp_round || '—' }}</b>
        </div>
        <div v-if="ov.batch.no_rule_files && ov.batch.no_rule_files.length" class="no-rule" style="margin-top:10px;">
          ⚠ 无对应对比规则（未对比）：<FoldHint :text="ov.batch.no_rule_files.join('、')" />
        </div>
        <div v-if="ov.batch.extract_failed && ov.batch.extract_failed.length" class="no-rule" style="margin-top:10px;">
          🗜 解压失败（附具体文件名）：<FoldHint :text="ov.batch.extract_failed.join('；')" />
        </div>
        <div v-if="ov.batch.missing_files && ov.batch.missing_files.length" class="no-rule" style="margin-top:10px;">
          ❓ 未能读取到相应文件（昵称 · 通配名）：<FoldHint :text="ov.batch.missing_files.join('；')" />
        </div>
      </div>
    </div>

    <!-- 关注字段监测（昵称命中才有内容；批次运行中显示等待） -->
    <DiscardCard :batch-id="ov.batch.batch_id" />

    <div class="card">
      <div class="card-head">📄 文件对比结果（点击查看单文件详情）
        <div class="head-actions">
          <button class="mini-btn" @click="$emit('summary')"
                  title="打开批次情况总结（概览 / 偏离度 Top / 关注字段监测，可下载 HTML）">📋 批次情况总结</button>
          <a class="mini-btn" :href="exportHref"
             title="导出批次明细 Excel：文件昵称 / 归属组 / 对比配置 / 对比详情（记录总数与差异情况）。已选归属组时只导出该组">⬇ 导出明细 Excel{{ groupFilter ? '（' + groupFilter + '）' : '' }}</a>
          <a class="mini-btn" :href="exportAllHref"
             title="打包下载批次内每个表：全量差异CSV（与单作业导出同逻辑，含尾部区）+ 差异对比 Excel（总览+差异记录详情）（zip）">📦 打包下载全部表</a>
          <ListPager :page="pgChildren.page" :pages="pgChildren.pages" :total="pgChildren.total" :size="pgChildren.size"
                     @go="pgChildren.go" @resize="pgChildren.resize" />
        </div>
      </div>
      <div class="card-body" style="padding:12px 18px;">
        <div style="display:flex; flex-wrap:wrap; gap:10px; align-items:center;">
          <div class="star-filter">
            <button :class="{active: starFilter==='all'}" @click="starFilter='all'">全部 {{ starCounts.total }}</button>
            <button :class="{active: starFilter==='starred'}" @click="starFilter='starred'">★ 已星标 {{ starCounts.starred }}</button>
            <button :class="{active: starFilter==='unstarred'}" @click="starFilter='unstarred'">☆ 未星标 {{ starCounts.unstarred }}</button>
          </div>
          <label v-if="groupOptions.length" style="display:flex; align-items:center; gap:6px; font-size:13px; color:var(--text-soft);">
            归属组
            <select v-model="groupFilter" class="styled-select" style="min-width:160px;">
              <option value="">全部组 ({{ starCounts.total }})</option>
              <option v-for="g in groupOptions" :key="g.name" :value="g.name">{{ g.name }} ({{ g.count }})</option>
            </select>
          </label>
        </div>
        <div class="field" style="margin-top:10px;"><input v-model="q" placeholder="🔎 按昵称 / 文件名 / 归属组模糊搜索" /></div>
      </div>
      <div>
        <div class="empty" v-if="!children.length">无匹配文件</div>
        <div class="job-row" v-for="c in pgChildren.paged" :key="c.job_id" @click="open(c.job_id)">
          <button class="star-btn" :class="{on: c.starred}" @click.stop="toggleStar(c)" :title="c.starred ? '取消星标' : '加星标'">{{ c.starred ? '★' : '☆' }}</button>
          <span class="nick-badge" v-if="nickOf(c)" :title="'配置昵称 ' + nickOf(c)">{{ nickOf(c) }}</span>
          <span class="jid">{{ baseName(c.file_a) }}</span>
          <span class="group-badge" v-if="(c.config||{}).group">{{ c.config.group }}</span>
          <span class="badge-status" :class="c.status">{{ c.status }}</span><button v-if="c.status === 'error'" class="mini-btn" style="margin-left:6px;" @click.stop="retryChild(c)" title="重试该失败子作业（重新入队执行）">↻ 重试</button><span v-if="c.incr_state" class="badge-incr" :class="{ 'incr-empty': c.incr_state === '增量-空文本' }" title="增量过滤（ADDMOD）已生效">⤴ {{ c.incr_state }}</span><span v-if="c.key_warning" class="badge-keywarn" title="主键配置在新旧文本中存在重复键，无法唯一定位记录，该对比配置需要重检">⚠ 主键重复·配置需重检</span>
          <span v-if="c.summary" class="badge-grade" :class="gradeOf(c.summary).cls" :title="'状态情况：数量差 ' + gradeOf(c.summary).diff + '（偏离 ' + gradeOf(c.summary).pct + '%）'">{{ gradeOf(c.summary).label }}</span>
          <span class="count" v-if="c.summary">匹配 {{ c.summary.equal }} · 差异 <b style="color:var(--diff-bar)">{{ c.summary.diff }}</b> · <span :style="c.summary.only_a + c.summary.only_b > 0 ? 'color:var(--diff-text);font-weight:700;' : ''">缺失 {{ c.summary.only_a + c.summary.only_b }}（{{ srcA(c.config) }}有{{ srcB(c.config) }}无 {{ c.summary.only_a }} / {{ srcB(c.config) }}有{{ srcA(c.config) }}无 {{ c.summary.only_b }}）</span></span>
          <span class="lock-ico" v-if="c.locked" title="已锁定">🔒</span>
        </div>
      </div>
    </div>
  </div>
  <div v-else class="loading">加载中…</div>
  <IncrCondModal v-if="incrModal.open" :rows="incrModal.rows"
                 @confirm="onIncrConfirm" @cancel="onIncrCancel" />`,
};

/* ---------- 设置页（AI 接入配置） ---------- */
const SettingsPage = {
  emits: ["edit-split-config"],
  setup(props, { emit }) {
    const providers = AI_PROVIDERS;
    const form = reactive({ provider: "custom", protocol: "openai", base_url: "", api_key: "", model: "", timeout: 60, enabled: false, max_concurrency: 2 });
    const apiKeySet = ref(false);
    const busy = ref(false); const toast = ref(""); const test = reactive({ msg: "", ok: null });

    const curModels = computed(() => {
      const p = providers.find(x => x.id === form.provider);
      return p ? p.models : [];
    });
    function pickProvider() {
      const p = providers.find(x => x.id === form.provider);
      if (p && p.id !== "custom") {
        form.base_url = p.base_url;
        form.protocol = p.protocol || "openai";
        if (p.models.length && !p.models.includes(form.model)) form.model = p.models[0];
      }
    }
    async function load() {
      try {
        const r = await api("/api/settings/ai");
        form.base_url = r.base_url || ""; form.model = r.model || "";
        form.timeout = r.timeout || 60; form.enabled = r.enabled; apiKeySet.value = r.api_key_set;
        form.protocol = r.protocol || "openai";
        form.max_concurrency = r.max_concurrency || 2;
        const hit = providers.find(p => p.base_url === r.base_url && (p.protocol || "openai") === form.protocol);
        form.provider = hit ? hit.id : "custom";
      } catch (e) {}
    }
    onMounted(load);

    async function save() {
      busy.value = true; toast.value = ""; test.msg = "";
      try {
        const payload = { protocol: form.protocol, base_url: form.base_url, model: form.model,
                          timeout: Number(form.timeout) || 60, enabled: true,
                          max_concurrency: Number(form.max_concurrency) || 2 };
        if (form.api_key) payload.api_key = form.api_key;  // 留空=不改
        const r = await jpost("/api/settings/ai", payload);
        apiKeySet.value = r.api_key_set; form.api_key = "";
        toast.value = "已保存"; setTimeout(() => toast.value = "", 1500);
      } catch (e) { toast.value = "保存失败: " + e.message; }
      finally { busy.value = false; }
    }
    async function testConn() {
      test.msg = "测试中…"; test.ok = null;
      try {
        const r = await jpost("/api/settings/ai/test", {});
        test.ok = r.ok; test.msg = r.ok ? ("连接成功（" + (r.model || "") + "）") : ("失败: " + (r.error || ""));
      } catch (e) { test.ok = false; test.msg = "失败: " + e.message; }
    }

    // 并发设置
    const rt = reactive({ max_workers: 4, msg: "" });
    async function loadRuntime() {
      try { const r = await api("/api/settings/runtime"); rt.max_workers = r.max_workers; } catch (e) {}
    }
    async function saveRuntime() {
      try {
        const r = await jpost("/api/settings/runtime", { max_workers: Number(rt.max_workers) || 1 });
        rt.max_workers = r.max_workers; rt.msg = "已保存，最大并发分析文件数 = " + r.max_workers;
        setTimeout(() => rt.msg = "", 2500);
      } catch (e) { rt.msg = "保存失败: " + e.message; }
    }
    onMounted(loadRuntime);

    // 列名映射导入
    const imp = reactive({ busy: false, msg: "", ok: null, files: [] });
    function onImpFiles(ev) { imp.files = Array.from(ev.target.files); }
    async function importStructure() {
      if (!imp.files.length) { imp.msg = "请先选择 CSV 文件（报表类型表 + 字段配置表）"; imp.ok = false; return; }
      imp.busy = true; imp.msg = "导入中…"; imp.ok = null;
      try {
        const fd = new FormData();
        for (const f of imp.files) fd.append("files", f);
        const r = await api("/api/configs/import-structure", { method: "POST", body: fd });
        imp.ok = true;
        imp.msg = "导入成功，映射已落库：报表类型 " + r.types + " 个（昵称↔文件名/归属组）、字段 "
          + r.fields + " 条（昵称↔字段名/类型）。对比作业按文件名自动注入列名，AI 分析产物按归属组命名。";
      } catch (e) { imp.ok = false; imp.msg = "导入失败: " + e.message; }
      finally { imp.busy = false; }
    }

    // 基线导入（写入 default.conf）
    const base = reactive({ busy: false, msg: "", ok: null, files: [] });
    function onBaseFiles(ev) { base.files = Array.from(ev.target.files); }
    async function importBaseline() {
      if (!base.files.length) { base.msg = "请先选择基线配置文件（.conf/.txt/.json）"; base.ok = false; return; }
      base.busy = true; base.msg = "导入中…"; base.ok = null;
      try {
        const fd = new FormData();
        for (const f of base.files) fd.append("files", f);
        const r = await api("/api/configs/import-baseline", { method: "POST", body: fd });
        base.ok = true; base.msg = "基线导入成功：" + r.imported + " 条已写入 " + r.file + "（" + (r.nicknames || []).join("、") + "）";
      } catch (e) { base.ok = false; base.msg = "导入失败: " + e.message; }
      finally { base.busy = false; }
    }
    // 配置导出（需求④）：fmt=conf 纯文本（全部生效规则，可直接回导，含修改时间注释）/ xlsx Excel
    function exportConfigs(fmt) {
      window.location = "/api/configs/export" + (fmt && fmt !== "xlsx" ? "?fmt=" + fmt : "");
    }

    // Excel 回导（需求④闭环）：解析导出的 Excel「生效配置」Sheet，按（昵称+通配名）合并写入 current.conf
    const xl = reactive({ busy: false, msg: "", ok: null, file: null });
    function onXlFile(ev) { xl.file = ev.target.files[0] || null; }
    async function importExcel() {
      if (!xl.file) { xl.msg = "请先选择导出的配置 Excel（.xlsx）"; xl.ok = false; return; }
      xl.busy = true; xl.msg = "导入中…"; xl.ok = null;
      try {
        const fd = new FormData();
        fd.append("file", xl.file);
        const r = await api("/api/configs/import-excel", { method: "POST", body: fd });
        xl.ok = true;
        xl.msg = "导入成功：" + r.imported + " 条已合并写入 " + r.file
            + ((r.skipped || []).length ? "（跳过 " + r.skipped.length + " 条：" + r.skipped.join("、") + "）" : "");
      } catch (e) { xl.ok = false; xl.msg = "导入失败: " + e.message; }
      finally { xl.busy = false; }
    }

    // 特殊编码字段映射导入（混合编码栏位转码，如 EBCDIC 文件内嵌 UTF-16 字段）
    const cs = reactive({ busy: false, msg: "", ok: null, file: null, status: null });
    function onCsFile(ev) { cs.file = ev.target.files[0] || null; }
    async function importCharset() {
      if (!cs.file) { cs.msg = "请先选择数据表结构 Excel（.xlsx）"; cs.ok = false; return; }
      cs.busy = true; cs.msg = "导入中…"; cs.ok = null;
      try {
        const fd = new FormData();
        fd.append("file", cs.file);
        const r = await api("/api/charset-map/import", { method: "POST", body: fd });
        cs.ok = true;
        cs.msg = "导入成功：数据表 " + r.tables + " 个、特殊编码字段 " + r.fields + " 条（" + r.source_file + "）"
          + (r.db_available ? "，已同步 H2 镜像" : "");
        loadCharsetStatus();
      } catch (e) { cs.ok = false; cs.msg = "导入失败: " + e.message; }
      finally { cs.busy = false; }
    }
    async function loadCharsetStatus() {
      try { cs.status = await api("/api/charset-map/status"); } catch (e) {}
    }
    onMounted(loadCharsetStatus);

    // CTIS 动态栏位配置导入（'~~' 子栏位展开规则，全量替换）
    const ctdyn = reactive({ busy: false, msg: "", ok: null, file: null, status: null });
    function onCtDynFile(ev) { ctdyn.file = ev.target.files[0] || null; }
    async function importCtDyn() {
      if (!ctdyn.file) { ctdyn.msg = "请先选择动态栏位配置 Excel（.xlsx）"; ctdyn.ok = false; return; }
      ctdyn.busy = true; ctdyn.msg = "导入中…"; ctdyn.ok = null;
      try {
        const fd = new FormData();
        fd.append("file", ctdyn.file);
        const r = await api("/api/ctis-dyn/import", { method: "POST", body: fd });
        ctdyn.ok = true;
        ctdyn.msg = "导入成功：适用文本 " + r.applies + " 行、子栏位 " + r.items + " 条（"
          + (r.dyn_names || []).join("、") + "）"
          + (r.db_available ? "，已同步 H2 镜像" : "");
        if (r.warnings && r.warnings.length) {
          ctdyn.msg += "；告警：" + r.warnings.join("；");
        }
        loadCtDynStatus();
      } catch (e) { ctdyn.ok = false; ctdyn.msg = "导入失败: " + e.message; }
      finally { ctdyn.busy = false; }
    }
    async function loadCtDynStatus() {
      try { ctdyn.status = await api("/api/ctis-dyn/status"); } catch (e) {}
    }
    onMounted(loadCtDynStatus);

    // 关注字段监测导入（DISCARD.xlsx，全量替换）
    const discard = reactive({ busy: false, msg: "", ok: null, file: null, status: null });
    function onDiscardFile(ev) { discard.file = ev.target.files[0] || null; }
    async function importDiscard() {
      if (!discard.file) { discard.msg = "请先选择关注字段监测 Excel（.xlsx）"; discard.ok = false; return; }
      discard.busy = true; discard.msg = "导入中…"; discard.ok = null;
      try {
        const fd = new FormData();
        fd.append("file", discard.file);
        const r = await api("/api/discard-fields/import", { method: "POST", body: fd });
        discard.ok = true;
        discard.msg = "导入成功：监测 " + r.count + " 条 / " + r.nickname_count + " 个昵称（"
          + (r.nicknames || []).join("、") + "）"
          + (r.db_available ? "，已同步 H2 镜像" : "");
        if (r.warnings && r.warnings.length) {
          discard.msg += "；告警：" + r.warnings.join("；");
        }
        loadDiscardStatus();      } catch (e) { discard.ok = false; discard.msg = "导入失败: " + e.message; }
      finally { discard.busy = false; }
    }
    async function loadDiscardStatus() {
      try { discard.status = await api("/api/discard-fields/status"); } catch (e) {}
    }
    async function clearDiscard() {
      const ok = await askConfirm("确认清空全部关注字段监测配置？后续对比将不再采集监测栏位。", { okText: "清空" });
      if (!ok) return;
      try {
        await api("/api/discard-fields", { method: "DELETE" });
        discard.msg = "已清空监测配置"; discard.ok = true;
        loadDiscardStatus();
      } catch (e) { discard.ok = false; discard.msg = "清空失败: " + e.message; }
    }
    onMounted(loadDiscardStatus);

    // 生成路径设置（任务管理：差异CSV导出目录；AI 分析结果随该目录）
    const dirs = reactive({ export_dir: "", msg: "", ok: null });
    async function loadDirs() {
      try {
        const r = await api("/api/settings/tasks");
        dirs.export_dir = r.export_dir || "";
      } catch (e) {}
    }
    async function saveDirs() {
      dirs.msg = "保存中…"; dirs.ok = null;
      try {
        await jpost("/api/settings/tasks", { export_dir: dirs.export_dir.trim() });
        dirs.ok = true; dirs.msg = "已保存，重新生成的任务将使用新路径";
        setTimeout(() => dirs.msg = "", 2500);
      } catch (e) { dirs.ok = false; dirs.msg = "保存失败: " + e.message; }
    }
    onMounted(loadDirs);

    // 临时解压设置（压缩文件预解压）：目录 + 预解压数量，保存即热生效并持久化 config.ini
    const extract = reactive({ extract_dir: "", pre_extract_count: 8, msg: "", ok: null });
    async function loadExtract() {
      try {
        const r = await api("/api/settings/extract");
        extract.extract_dir = r.extract_dir || "";
        extract.pre_extract_count = r.pre_extract_count || 8;
      } catch (e) {}
    }
    async function saveExtract() {
      extract.msg = "保存中…"; extract.ok = null;
      const n = parseInt(extract.pre_extract_count, 10);
      if (isNaN(n) || n < 1) { extract.ok = false; extract.msg = "预解压数量需为 ≥1 的整数"; return; }
      try {
        const r = await jpost("/api/settings/extract",
                { extract_dir: extract.extract_dir.trim(), pre_extract_count: n });
        extract.extract_dir = r.extract_dir; extract.pre_extract_count = r.pre_extract_count;
        extract.ok = true; extract.msg = "已保存并立即生效";
        setTimeout(() => extract.msg = "", 2500);
      } catch (e) { extract.ok = false; extract.msg = "保存失败: " + e.message; }
    }
    onMounted(loadExtract);

    // JVM 运行参数（config.ini [jvm] jvm_opts）：启动脚本注入，保存后需重启服务生效
    const jvm = reactive({ opts: "", baked: [], msg: "", ok: null });
    async function loadJvm() {
      try {
        const r = await api("/api/settings/jvm");
        jvm.opts = r.opts || ""; jvm.baked = r.baked || [];
      } catch (e) {}
    }
    async function saveJvm() {
      jvm.msg = "保存中…"; jvm.ok = null;
      try {
        const r = await jpost("/api/settings/jvm", { opts: jvm.opts.trim() });
        jvm.opts = r.opts; jvm.ok = true; jvm.msg = r.note || "已保存，重启服务后生效";
      } catch (e) { jvm.ok = false; jvm.msg = "保存失败: " + e.message; }
    }
    onMounted(loadJvm);

    // ---- 拆分规则管理（文本拆分规则在此查看/修改/删除，编辑跳转拆分页） ----
    const splitCfgs = ref([]);
    async function loadSplitConfigs() {
      try { splitCfgs.value = (await api("/api/split-configs")).configs || []; } catch (e) {}
    }
    onMounted(loadSplitConfigs);
    async function delSplitConfig(nick) {
      const go = await askConfirm("确认删除拆分规则配置「" + nick + "」？", { danger: true, okText: "删除" });
      if (!go) return;
      try { await api("/api/split-configs/" + encodeURIComponent(nick), { method: "DELETE" });
            await loadSplitConfigs(); notify("已删除「" + nick + "」", "ok"); }
      catch (e) { notify(e.message, "error"); }
    }

    // ---- 普通文本比对配置 导入/导出（需求⑤：设置页独立 section）----
    const tl = reactive({ busy: false, ok: null, msg: "" });
    async function importTl(ev) {
      const f = ev.target.files && ev.target.files[0];
      if (!f) return;
      tl.busy = true; tl.msg = ""; tl.ok = null;
      try {
        const text = await f.text();
        const parsed = JSON.parse(text);
        const items = Array.isArray(parsed) ? parsed : (parsed.configs || parsed.items);
        if (!Array.isArray(items) || !items.length) throw new Error("文件内无 configs 数组");
        const r = await jpost("/api/textline-configs/import", { configs: items });
        tl.ok = true;
        tl.msg = "导入完成：保存 " + r.saved + " 条" + ((r.errors || []).length
            ? "；失败 " + r.errors.length + " 条（" + r.errors.join("；") + "）" : "");
      } catch (e) { tl.ok = false; tl.msg = "导入失败: " + e.message; }
      finally { tl.busy = false; ev.target.value = ""; }
    }

    // ---- 配置锁闭（🔒 需求③）：开启/解除均需管理密钥（与 configs/.admin_key 字面量一致）----
    const lockModal = reactive({ open: false, action: "", key: "", busy: false, err: "" });
    function openLock(action) {
      lockModal.open = true; lockModal.action = action; lockModal.key = "";
      lockModal.busy = false; lockModal.err = "";
    }
    async function submitLock() {
      lockModal.busy = true; lockModal.err = "";
      try {
        await setLockState(lockModal.action, lockModal.key);
        lockModal.open = false;
        notify(lockModal.action === "lock" ? "已开启配置锁闭" : "已解除配置锁闭", "ok");
      } catch (e) {
        lockModal.err = e.message;
      } finally { lockModal.busy = false; }
    }

    return { providers, form, apiKeySet, busy, toast, test, curModels, pickProvider, save, testConn,
             splitCfgs, loadSplitConfigs, delSplitConfig,
             rt, saveRuntime, imp, onImpFiles, importStructure,
             base, onBaseFiles, importBaseline, exportConfigs, xl, onXlFile, importExcel,
             cs, onCsFile, importCharset,
             ctdyn, onCtDynFile, importCtDyn,
             discard, onDiscardFile, importDiscard, clearDiscard,
             dirs, loadDirs, saveDirs,
             extract, loadExtract, saveExtract,
             jvm, loadJvm, saveJvm,
             tl, importTl,
             cfgLock, lockModal, openLock, submitLock };
  },
  template: `
  <div>
    <PageHeader title="设置" sub="AI 接入 · 数据映射 · 配置版本 · 任务路径 —— 所有修改即时生效并持久化" />

    <!-- 🔒 配置锁闭：开关 + 管理密钥（需求③）；锁闭期间下方所有设置模糊不可见、不可操作 -->
    <div class="card lock-card">
      <div class="card-body lock-row">
        <template v-if="!cfgLock.locked">
          <span>🔓 配置未锁闭（修改会写入本地配置文件）</span>
          <button class="btn" @click="openLock('lock')">🔒 开启锁闭</button>
        </template>
        <template v-else>
          <span class="lock-on">🔒 配置已锁闭：所有设置项已隐藏，配置修改仅驻留本次页面不会持久化</span>
          <button class="btn" @click="openLock('unlock')">🔓 解除锁闭</button>
        </template>
      </div>
    </div>

    <div v-if="lockModal.open" class="modal-mask" @click.self="lockModal.open = false">
      <div class="modal lock-modal">
        <div class="modal-head">{{ lockModal.action === 'lock' ? '开启配置锁闭' : '解除配置锁闭' }}
          <button class="modal-x" @click="lockModal.open = false">✕</button></div>
        <div class="modal-body">
          <p class="ai-hint" style="margin-top:0;">请输入管理密钥{{ lockModal.action === 'lock' ? '开启' : '解除' }}锁闭（密钥校验通过才允许变更）。</p>
          <div class="field"><label>管理密钥</label>
            <input type="password" v-model="lockModal.key" @keyup.enter="submitLock"
                   placeholder="管理密钥" :disabled="lockModal.busy" /></div>
          <p v-if="lockModal.err" class="lock-err">⚠ {{ lockModal.err }}</p>
        </div>
        <div class="modal-foot">
          <button class="btn" @click="lockModal.open = false">取消</button>
          <button class="btn primary" :disabled="lockModal.busy || !lockModal.key" @click="submitLock">确认</button>
        </div>
      </div>
    </div>

    <div :class="{ 'lock-blur': cfgLock.locked }" :aria-hidden="cfgLock.locked ? 'true' : null">
    <div class="section-title">AI 分析</div>
    <div class="card">
    <div class="card-head">🤖 AI 大模型接入设置</div>
    <div class="card-body">
      <p class="ai-hint" style="margin-top:0;">
        支持 <b>OpenAI 兼容</b>（<code>/v1/chat/completions</code>）与 <b>Anthropic 原生</b>（<code>/v1/messages</code>）两种协议。对接 Claude Code 的 API：选「Anthropic Claude（原生）」预设、填 <code>sk-ant-…</code> 密钥即可。仅向模型发送<b>聚合统计</b>，<b>不发送任何单元格原始值</b>；配置保存后<b>即时生效</b>（写入服务端 <code>config.ini</code> [ai] 段，重启后仍有效）。
      </p>
      <div class="form-grid">
        <div class="field"><label>服务商预设</label>
          <select v-model="form.provider" @change="pickProvider">
            <option v-for="p in providers" :key="p.id" :value="p.id">{{ p.name }}</option>
          </select></div>
        <div class="field"><label>协议</label>
          <select v-model="form.protocol">
            <option value="openai">OpenAI 兼容 (/v1/chat/completions)</option>
            <option value="anthropic">Anthropic 原生 (/v1/messages)</option>
          </select></div>
        <div class="field mono"><label>Base URL</label>
          <input v-model="form.base_url" :placeholder="form.protocol==='anthropic' ? 'https://api.anthropic.com' : 'https://api.openai.com/v1'" /></div>
        <div class="field"><label>模型</label>
          <input v-model="form.model" list="model-list" placeholder="模型名称" />
          <datalist id="model-list"><option v-for="m in curModels" :key="m" :value="m" /></datalist></div>
        <div class="field"><label>API Key {{ apiKeySet ? '（已配置，留空不改）' : '' }}</label>
          <input v-model="form.api_key" type="password" :placeholder="apiKeySet ? '●●●●●●（保留现有）' : 'sk-...'" /></div>
        <div class="field"><label>超时（秒）</label>
          <input v-model="form.timeout" type="number" /></div>
        <div class="field"><label>AI 并发上限（1–64）</label>
          <input v-model="form.max_concurrency" type="number" min="1" max="64" /></div>
      </div>
      <div class="btn-row">
        <button class="btn" @click="save" :disabled="busy">{{ busy ? '保存中…' : '保存' }}</button>
        <button class="btn ghost" @click="testConn">测试连接</button>
        <span v-if="test.msg" :style="{ color: test.ok ? 'var(--eq-bar)' : 'var(--diff-bar)', fontSize:'13px' }">{{ test.msg }}</span>
      </div>
    </div>
    </div>

    <div class="card">
      <div class="card-head">⚡ 批量分析并发度</div>
      <div class="card-body">
        <p class="ai-hint" style="margin-top:0;">目录批量对比时，系统按队列依次调度、最多同时分析 N 个文件，避免一次性占满内存/线程。修改即时生效。</p>
        <div class="form-grid">
          <div class="field"><label>单次最大并发分析文件数（1–64）</label>
            <input v-model="rt.max_workers" type="number" min="1" max="64" /></div>
        </div>
        <div class="btn-row">
          <button class="btn" @click="saveRuntime">保存并发设置</button>
          <span v-if="rt.msg" style="font-size:13px;color:var(--eq-bar);">{{ rt.msg }}</span>
        </div>
      </div>
    </div>

    <div class="section-title">数据映射与导入</div>
    <div class="card">
      <div class="card-head">🗺️ 列名映射导入（源系统字段配置）</div>
      <div class="card-body">
        <p class="ai-hint" style="margin-top:0;">上传源系统的两个 CSV，<b>纯映射落库</b>（不生成 .conf 对比配置）：<b>报表类型表</b> bat_report_type_parm（report_id 昵称 ↔ report_file_name 文件名、文件类型、归属组 ownership_group）；<b>字段配置表</b> bat_report_conf_field（report_id 昵称 ↔ field_index 定序的字段清单，含 field_name 字段名、field_format 类型、field_length 长度）。数据落库 H2 表 report_type_parm / report_conf_field：对比作业按文件名自动注入列名，AI 分析阶段附栏位属性辅助归纳。仅本地解析，不外发。</p>
        <div class="field"><label>选择 CSV 文件（可多选，含类型表 + 字段表）</label>
          <input type="file" accept=".csv" multiple @change="onImpFiles" /></div>
        <div class="btn-row">
          <button class="btn" @click="importStructure" :disabled="imp.busy">{{ imp.busy ? '导入中…' : '导入映射' }}</button>
          <span v-if="imp.msg" :style="{ color: imp.ok===false ? 'var(--diff-bar)' : 'var(--eq-bar)', fontSize:'13px' }">{{ imp.msg }}</span>
        </div>
      </div>
    </div>

    <div class="card">
      <div class="card-head">🔤 特殊编码字段映射导入（混合编码转码）</div>
      <div class="card-body">
        <p class="ai-hint" style="margin-top:0;">上传源系统<b>下传数据表结构 Excel</b>（含列名「数据表英文名 / 表内字段序号 / BOCS字段内部存储字符集」的 sheet），仅保留非 E 码的特殊字符集字段（如 UTF-16），落库 H2 表 <code>field_charset</code>。对比作业按<b>文件名匹配表名</b>后，对这些栏位做<b>按值探测转码 UTF-8</b>：仅主机单字节字符集（cp037/cp500/cp1047）文件启用、逐值校验，对侧正常文本原样保留（兼容只有一侧有特殊编码的场景），未命中映射的对比零开销。</p>
        <div class="field"><label>数据表结构 Excel（.xlsx，自动识别全部结构 sheet）</label>
          <input type="file" accept=".xlsx" @change="onCsFile" /></div>
        <div class="btn-row">
          <button class="btn" @click="importCharset" :disabled="cs.busy">{{ cs.busy ? '导入中…' : '导入编码映射' }}</button>
          <span v-if="cs.status" style="font-size:13px;color:var(--text-soft);">已导入：{{ cs.status.tables }} 表 / {{ cs.status.fields }} 字段{{ cs.status.source_file ? '（' + cs.status.source_file + '）' : '' }}{{ cs.status.db_available ? ' · H2 镜像正常' : ' · 纯文件模式' }}</span>
          <span v-if="cs.msg" :style="{ color: cs.ok===false ? 'var(--diff-bar)' : 'var(--eq-bar)', fontSize:'13px' }">{{ cs.msg }}</span>
        </div>
      </div>
    </div>

    <div class="card">
      <div class="card-head">🧩 CTIS 动态栏位配置导入（'~~' 子栏位展开）</div>
      <div class="card-body">
        <p class="ai-hint" style="margin-top:0;">上传 CTIS <b>动态栏位区域说明 Excel</b>（如 BXXF_BUFFER 区域说明）：<b>sheet1</b> 适用清单（适用文本名 = 报表昵称 report_id、关联行序号 = 文本内栏位序号、关联行名称 = 动态栏位逻辑名）；<b>sheet2</b> 子栏位明细（数据项名称 / 主键 / 数据类型长度 / <b>字段编号</b> / 对齐补位 / 描述 / 备注），落库 H2 表 <code>ctis_dyn_field</code> / <code>ctis_dyn_item</code>。启用条件（双条件）：报表类型表 parm_report_type=<b>CTS</b> 且适用清单命中该文本——对比时该栏位按 <code>~~+编号+内容</code> 展开为虚拟子栏位逐项比对（编号配对、顺序无关），结果展示 / 导出 / AI 栏位名按 <code>107-1B（数据项名称）</code> 命名。一个文件只允许一个关联行名称。导入为全量替换。</p>
        <div class="field"><label>动态栏位配置 Excel（.xlsx：sheet1 适用清单 + sheet2 子栏位明细）</label>
          <input type="file" accept=".xlsx" @change="onCtDynFile" /></div>
        <div class="btn-row">
          <button class="btn" @click="importCtDyn" :disabled="ctdyn.busy">{{ ctdyn.busy ? '导入中…' : '导入动态栏位配置' }}</button>
          <span v-if="ctdyn.status" style="font-size:13px;color:var(--text-soft);">已导入：{{ ctdyn.status.applies }} 适用行 / {{ ctdyn.status.items }} 子栏位（{{ (ctdyn.status.dyn_names||[]).join('、') }}，适用文本 {{ (ctdyn.status.texts||[]).join('、') }}）{{ ctdyn.status.db_available ? ' · H2 镜像正常' : ' · 纯文件模式' }}</span>
          <span v-if="ctdyn.msg" :style="{ color: ctdyn.ok===false ? 'var(--diff-bar)' : 'var(--eq-bar)', fontSize:'13px' }">{{ ctdyn.msg }}</span>
        </div>
      </div>
    </div>
    <div class="card">
      <div class="card-head">🔍 关注字段监测导入（DISCARD_COLS）</div>
      <div class="card-body">
        <p class="ai-hint" style="margin-top:0;">上传<b>关注字段监测 Excel</b>（列：文本名称 / 栏位 / 栏位名 / 含义 / <b>字段类型</b>（可选）；栏位为 ≥1 整数 1-based 同 KEYSEQ 语义；字段类型 = <b>1 废弃字段</b> / <b>2 功能未实施</b> / <b>3 无法对比</b> / <b>4 数据治理</b>，数字或文案均可，缺省按未指定处理），落库 H2 表 <code>discard_field</code>。批次对比、单文本对比、报表对比时按<b>昵称命中</b>自动采集这些栏位在 A/B 两侧数据行的<b>去重取值</b>（每侧上限 1000 个），批次完成后生成 <code>DISCARD_COLS.csv</code> 于 <code>results/{批次ID}/export/</code>，并在批次详情与批次情况总结中展示。<b>判定语义</b>：1 废弃字段 / 4 数据治理 = 新线（B）取值应为旧线（A）子集，超出即出报表；2 功能未实施 = 新旧线应完全一致，不一致即出报表；3 无法对比（时间戳/内部序号类）= 仅报表展示、不监控不列具体值。差异结果页对类型 1~4 的差异栏位显示 <code>[X-YYYY]</code> 前缀（如 <code>[1-废弃字段]</code>）。导入为全量替换。</p>
        <div class="field"><label>关注字段监测 Excel（.xlsx：文本名称 / 栏位 / 栏位名 / 含义 [/ 字段类型]）</label>
          <input type="file" accept=".xlsx" @change="onDiscardFile" /></div>
        <div class="btn-row">
          <button class="btn" @click="importDiscard" :disabled="discard.busy">{{ discard.busy ? '导入中…' : '导入监测配置' }}</button>
          <button class="btn ghost" v-if="discard.status && discard.status.count" @click="clearDiscard"
                  title="清空全部关注字段监测配置">清空监测配置</button>
          <span v-if="discard.status" style="font-size:13px;color:var(--text-soft);"
                >已导入：{{ discard.status.count }} 条 / {{ discard.status.nickname_count }} 个昵称{{ discard.status.source_file ? '（' + discard.status.source_file + '）' : '' }}{{ discard.status.db_available ? ' · H2 镜像正常' : ' · 纯文件模式' }}</span>
          <span v-if="discard.status && discard.status.count" class="type-counts"
                title="按字段类型分布：未指定 / 废弃字段 / 功能未实施 / 无法对比 / 数据治理">类型分布：未指定 {{ (discard.status.type_counts||{})['0'] || 0 }} · 废弃 {{ (discard.status.type_counts||{})['1'] || 0 }} · 未实施 {{ (discard.status.type_counts||{})['2'] || 0 }} · 无法对比 {{ (discard.status.type_counts||{})['3'] || 0 }} · 治理 {{ (discard.status.type_counts||{})['4'] || 0 }}</span>
          <span v-if="discard.msg" :style="{ color: discard.ok===false ? 'var(--diff-bar)' : 'var(--eq-bar)', fontSize:'13px' }">{{ discard.msg }}</span>
        </div>
      </div>
    </div>
    <div class="card">
      <div class="card-head">🪓 拆分规则管理（文本拆分）</div>
      <div class="card-body">
        <p class="ai-hint" style="margin-top:0;">文本拆分的分组规则配置（按配置昵称持久化）：<b>规则 = 分组</b>，按序求值、首条命中即归属，未命中归「其他」；规则内多条件支持 <b>且/或</b> 组合，条件类型：定值 / 包含 / 前缀 / 后缀 / <b>栏位正则</b> / <b>范围（起~止）</b>。<b>新增与修改</b>在「文本拆分」页编辑后保存；此处统一查看、修改（跳转）与删除。</p>
        <div class="btn-row">
          <button class="btn ghost" @click="emit('edit-split-config', '')">＋ 新增拆分规则</button>
          <button class="btn ghost" @click="loadSplitConfigs">刷新</button>
        </div>
        <div v-if="!splitCfgs.length" class="hint" style="color:var(--muted);font-size:13px;">暂无已保存的拆分规则配置。</div>
        <div class="job-row" v-for="c in splitCfgs" :key="c.nickname">
          <span class="jid">{{ c.nickname }}</span>
          <span class="count">{{ (c.rules||[]).length }} 条规则 · 分隔符「{{ c.delimiter }}」</span>
          <span class="row-actions" @click.stop>
            <button class="mini-btn" @click="emit('edit-split-config', c.nickname)">修改</button>
            <button class="mini-btn danger" @click="delSplitConfig(c.nickname)">删除</button>
          </span>
        </div>
      </div>
    </div>
    <div class="section-title">配置版本管理</div>
    <div class="card">
      <div class="card-head">📥 配置版本管理（基线 / 变更 / 导出）</div>
      <div class="card-body">
        <p class="ai-hint" style="margin-top:0;">
          <b>基线导入</b>：上传 .conf/.txt/.json 配置文件，合并写入 <code>default.conf</code> 作为基线（初次导入用）。
          基线导入会写入 <code>default.conf</code> 并复制生成一份 <code>current.conf</code>。此后页面上的所有配置修改**默认只写入 <code>current.conf</code>**（结果页保存可在下拉中改选其他配置文件，只写所选文件、互不影响）；列名信息来自【列名映射导入】落库的字段映射（对比时按文件名自动注入）。
          <b>配置导出</b>：conf 纯文本（全部生效规则，含各来源文件修改时间注释，可直接回导）或 Excel（Sheet1 生效配置含修改时间列；Sheet2 基线↔生效对比）；<b>Excel 回导</b>按（昵称+通配名）合并写入 current.conf。
        </p>
        <div class="field"><label>基线配置文件（.conf/.txt/.json，可多选）</label>
          <input type="file" accept=".conf,.txt,.json" multiple @change="onBaseFiles" /></div>
        <div class="field"><label>Excel 回导（选本页导出的配置 Excel .xlsx）</label>
          <input type="file" accept=".xlsx" @change="onXlFile" /></div>
        <div class="btn-row">
          <button class="btn ghost" @click="importBaseline" :disabled="base.busy">{{ base.busy ? '导入中…' : '导入为基线' }}</button>
          <button class="btn ghost" @click="importExcel" :disabled="xl.busy">{{ xl.busy ? '导入中…' : '⬆ 导入 Excel 到 current.conf' }}</button>
          <button class="btn" @click="exportConfigs('conf')">⬇ 导出 conf</button>
          <button class="btn" @click="exportConfigs('xlsx')">⬇ 导出配置 Excel</button>
          <span v-if="base.msg" :style="{ color: base.ok===false ? 'var(--diff-bar)' : 'var(--eq-bar)', fontSize:'13px' }">{{ base.msg }}</span>
          <span v-if="xl.msg" :style="{ color: xl.ok===false ? 'var(--diff-bar)' : 'var(--eq-bar)', fontSize:'13px' }">{{ xl.msg }}</span>
        </div>
      </div>
    </div>
    <div class="card">
      <div class="card-head">📄 普通文本比对配置 导入/导出</div>
      <div class="card-body">
        <p class="ai-hint" style="margin-top:0;">
          普通文本比对（每行字符位置区间主键 · 整行逐字核对）的命名配置存于独立存储 <code>textline_configs.jsonl</code>，本节用于跨环境迁移：<b>导出</b>下载全部配置（昵称/配置组/文件名正则/主键区间/编码/来源）为 JSON；<b>导入</b>按昵称合并覆盖（非法条目逐条报错不中断）。</p>
        <div class="btn-row">
          <a class="btn" href="/api/textline-configs/export" download>⬇ 导出配置 JSON</a>
          <label class="btn ghost" style="margin:0;">⬆ 导入配置 JSON<input type="file" accept=".json" style="display:none;" @change="importTl" :disabled="tl.busy" /></label>
          <span v-if="tl.msg" :style="{ color: tl.ok===false ? 'var(--diff-bar)' : 'var(--eq-bar)', fontSize:'13px' }">{{ tl.msg }}</span>
        </div>
      </div>
    </div>
    <div class="section-title">任务与路径</div>
    <div class="card">
      <div class="card-head">📁 任务生成路径设置</div>
      <div class="card-body">
        <p class="ai-hint" style="margin-top:0;">「任务管理」页中每次对比完成自动生成的产物目录。留空使用默认 <code>results/{批次ID}/export</code>。<b>差异CSV导出</b>与<b>AI分析（Markdown）</b>均写入该目录；AI 分析文件名为 <code>[归属组]文件昵称_实际文件名.md</code>。修改即时生效，对之后（重新）生成的任务生效。</p>
        <div class="form-grid">
          <div class="field mono"><label>导出目录（差异 CSV + AI 分析）</label>
            <input v-model="dirs.export_dir" placeholder="默认 results/{batch}/export" /></div>
        </div>
        <div class="btn-row">
          <button class="btn" @click="saveDirs">保存路径设置</button>
          <span v-if="dirs.msg" :style="{ color: dirs.ok===false ? 'var(--diff-bar)' : 'var(--eq-bar)', fontSize:'13px' }">{{ dirs.msg }}</span>
        </div>
      </div>
    </div>

    <div class="card">
      <div class="card-head">🗜 临时解压设置（压缩文件预解压）</div>
      <div class="card-body">
        <p class="ai-hint" style="margin-top:0;">目录批量对比时 <code>*.gz</code> 压缩文件（含 <code>.YYYYMMDD+1位标识</code> 日期后缀）先复制到临时解压目录解压再对比，原目录不改动；解压产物随对比完成自动删除。预解压数量 = 已解压待比文本的动态补位上限（按 PRISEQ 优先级排序）。修改保存后<b>立即热生效</b>并持久化到 config.ini。</p>
        <div class="form-grid">
          <div class="field mono"><label>临时解压目录（相对路径按数据目录解析）</label>
            <input v-model="extract.extract_dir" placeholder="默认 ./temp" /></div>
          <div class="field"><label>预解压数量（并行度×2 可按需调整）</label>
            <input v-model="extract.pre_extract_count" type="number" min="1" max="200" placeholder="默认 8" /></div>
        </div>
        <div class="btn-row">
          <button class="btn" @click="saveExtract">保存解压设置</button>
          <span v-if="extract.msg" :style="{ color: extract.ok===false ? 'var(--diff-bar)' : 'var(--eq-bar)', fontSize:'13px' }">{{ extract.msg }}</span>
        </div>
      </div>
    </div>

    <div class="card">
      <div class="card-head">☕ JVM 运行参数（config.ini [jvm]）</div>
      <div class="card-body">
        <p class="ai-hint" style="margin-top:0;">启动脚本在<b>进程启动时</b>读取 config.ini 的 <code>jvm_opts</code> 注入 JVM（当前工作目录优先，其次程序目录）；空 = 仅使用内置缺省（{{ jvm.baked.join(' ') }}）。环境变量 <code>TEXT_DIFF_JAVA_OPTS</code> / <code>JAVA_OPTS</code> 仍可覆盖。保存写入 config.ini 后需<b>重启服务</b>生效（可在 /api/health 的 max_memory_mb 核对实际堆）。</p>
        <div class="field mono">
          <label>JVM 参数（空格分隔，如 -Xmx4g -XX:+UseG1GC）</label>
          <input v-model="jvm.opts" placeholder="如 -Xmx4g；留空 = 仅内置缺省" />
        </div>
        <div class="btn-row">
          <button class="btn" @click="saveJvm">保存 JVM 参数</button>
          <span v-if="jvm.msg" :style="{ color: jvm.ok===false ? 'var(--diff-bar)' : 'var(--eq-bar)', fontSize:'13px' }">{{ jvm.msg }}</span>
        </div>
      </div>
    </div>
    <div class="toast" v-if="toast">{{ toast }}</div>
    </div><!-- /lock-blur -->
  </div>`,
};

/* ---------- 任务管理页（批次 → 作业 → 默认生成任务：差异CSV导出 / AI分析） ---------- */
const TASK_TYPE_TEXT = { export_diff: "差异CSV导出", ai_analysis: "AI分析（文本模板）" };
const TASK_STATUS_TEXT = { pending: "待开始", running: "进行中", done: "已完成", failed: "失败" };
const TaskManagerPage = {
  emits: ["open", "open-batch"],
  setup(props, { emit }) {
    const batches = ref([]); const standalone = ref([]);
    const tasks = ref([]);           // 全量任务记录（含 job 元信息）
    const openBatches = reactive(new Set());
    const openJobs = reactive(new Set());
    const selTasks = reactive(new Set()); // 批量重新生成选中的任务
    const runAt = ref("");                // 可选执行时间（datetime-local；空 = 立即）
    const q = ref("");
    const nowSec = ref(Math.floor(Date.now() / 1000)); // running 任务实时计时的走针基准
    setInterval(() => { nowSec.value = Math.floor(Date.now() / 1000); }, 1000);
    let timer = null; let stopped = false;
    async function load() {
      try {
        const [jl, tl] = await Promise.all([api("/api/joblist"), api("/api/tasks")]);
        batches.value = jl.batches; standalone.value = jl.standalone;
        tasks.value = tl.tasks || [];
        // 展开中的未完成批次持续刷新子作业（建档准备中作业陆续加入）
        for (const id of openBatches) {
          const b = batches.value.find(x => x.batch.batch_id === id);
          if (b && b.status !== "done") {
            try { const r = await api("/api/batches/" + id); batchChildren[id] = r.children || []; } catch (e) {}
          }
        }
      } catch (e) {}
      if (!stopped) timer = setTimeout(load, 2500);
    }
    onMounted(load);

    const tasksOf = (jobId) => tasks.value.filter(t => t.job_id === jobId);
    const typeText = (t) => TASK_TYPE_TEXT[t.task_type] || t.task_type;
    const statusText = (t) => TASK_STATUS_TEXT[t.status] || t.status;
    const fileName = (t) => (t.file_a || "").split(/[\\/]/).pop();
    // 执行耗时：完成任务 = 结束-开始；进行中 = 实时已运行（nowSec 走针驱动刷新）；未开始 = 不显示
    const durTask = (t) => {
      if (t.status === "running") return t.started_at > 0 ? "已运行 " + fmtDur(nowSec.value - t.started_at) : "";
      if ((t.status === "done" || t.status === "failed") && t.started_at > 0 && t.finished_at > 0)
        return "耗时 " + fmtDur(t.finished_at - t.started_at);
      return "";
    };
    const durJob = (j) => {
      if (j.status === "running") return j.started_at > 0 ? "已运行 " + fmtDur(nowSec.value - j.started_at) : "";
      if ((j.status === "done" || j.status === "error") && j.started_at > 0 && j.finished_at > 0)
        return "耗时 " + fmtDur(j.finished_at - j.started_at);
      return "";
    };
    const durBatch = (b) => {
      const s = b.batch.started_at || 0, f = b.batch.finished_at || 0;
      if (b.status === "running") return s > 0 ? "已运行 " + fmtDur(nowSec.value - s) : "";
      if ((b.status === "done" || b.status === "error") && s > 0 && f > 0)
        return "总耗时 " + fmtDur(f - s);
      return "";
    };
    function toggle(set, id) { set.has(id) ? set.delete(id) : set.add(id); }
    // 展开批次时懒加载其子作业列表（层级与对比结果批次页一致）
    const batchChildren = reactive({});
    async function toggleBatch(id) {
      if (!openBatches.has(id) && !batchChildren[id]) {
        try {
          const r = await api("/api/batches/" + id);
          batchChildren[id] = r.children || [];
        } catch (e) { batchChildren[id] = []; }
      }
      toggle(openBatches, id);
    }
    async function regen(id) {
      try { await api("/api/tasks/" + id + "/regenerate", { method: "POST" }); await load(); }
      catch (e) { notify("重新生成失败: " + e.message, "error"); }
    }
    function toggleTask(id) { selTasks.has(id) ? selTasks.delete(id) : selTasks.add(id); }
    // 作业级选择：勾选=选中该作业全部任务（差异CSV + AI分析），再点取消
    const jobAllSel = (jobId) => {
      const ts = tasksOf(jobId);
      return ts.length > 0 && ts.every(t => selTasks.has(t.task_id));
    };
    const toggleJobSel = (jobId) => {
      const ids = tasksOf(jobId).map(t => t.task_id);
      if (!ids.length) return;
      if (ids.every(id => selTasks.has(id))) ids.forEach(id => selTasks.delete(id));
      else ids.forEach(id => selTasks.add(id));
    };
    async function batchRegen() {
      if (!selTasks.size) return;
      const ids = [...selTasks];
      let run_at = 0;
      if (runAt.value) {
        const ms = new Date(runAt.value).getTime();
        if (isNaN(ms)) { notify("执行时间格式错误"); return; }
        run_at = Math.floor(ms / 1000);
      }
      const when = run_at ? "定时 " + new Date(run_at * 1000).toLocaleString() : "立即";
      if (!(await askConfirm(`将重新生成选中的 ${ids.length} 个任务（差异CSV/AI分析），执行方式：${when}。确认？`, { okText: "重新生成" }))) return;
      try {
        const r = await jpost("/api/tasks/batch-regenerate", { task_ids: ids, run_at });
        notify(`已提交 ${r.updated}/${r.requested} 个任务` + (run_at ? "（到点自动执行，可在任务行查看定时标记）" : ""));
        selTasks.clear(); runAt.value = "";
        await load();
      } catch (e) { notify("批量重新生成失败: " + e.message, "error"); }
    }
    async function delTask(id) {
      if (!(await askConfirm("确认删除该任务记录？（不删除已生成的产物文件）", { danger: true }))) return;
      try { await api("/api/tasks/" + id, { method: "DELETE" }); await load(); }
      catch (e) { notify(e.message, "error"); }
    }
    // ---- 搜索过滤 + 分页 lazy load（批次/单文件作业默认 50/页） ----
    const ql = computed(() => q.value.trim().toLowerCase());
    const fBatches = computed(() => !ql.value ? batches.value : batches.value.filter(b =>
      (b.batch.batch_id + " " + b.batch.dir_a + " " + b.batch.dir_b + " " + (b.batch.label || "")).toLowerCase().includes(ql.value)));
    const fStandalone = computed(() => !ql.value ? standalone.value : standalone.value.filter(j =>
      (j.job_id + " " + (j.file_a || "") + " " + (j.file_b || "")).toLowerCase().includes(ql.value)));
    const pgBatches = usePager(() => fBatches.value, 50);
    const pgJobs = usePager(() => fStandalone.value, 50);
    watch(q, () => { pgBatches.reset(); pgJobs.reset(); });
    // ---- CSV 分文件管理（2 万条/文件的切割产物） ----
    const openTaskFiles = reactive(new Set());
    const toggleTaskFiles = (id) => toggle(openTaskFiles, id);
    const fileNameOf = (p) => (p || "").split(/[\\/]/).pop();
    const fmtSize = (n) => n >= 1073741824 ? (n / 1073741824).toFixed(1) + " GB"
      : n >= 1048576 ? (n / 1048576).toFixed(1) + " MB"
      : n >= 1024 ? (n / 1024).toFixed(0) + " KB" : (n || 0) + " B";
    const taskZipUrl = (t) => "/api/tasks/" + t.task_id + "/files/zip";
    // 展开批次的子作业分页（默认 100/页，防超大批次展开卡顿）
    const childPg = reactive({});   // batchId -> {page, size}
    const childState = (id) => childPg[id] || (childPg[id] = { page: 1, size: 100 });
    const childTotal = (id) => (batchChildren[id] || []).length;
    const childPages = (id) => Math.max(1, Math.ceil(childTotal(id) / childState(id).size));
    const childPaged = (id) => {
      const st = childState(id);
      return (batchChildren[id] || []).slice((st.page - 1) * st.size, st.page * st.size);
    };
    const childGo = (id, n) => { const st = childState(id); st.page = Math.min(Math.max(1, (n | 0) || 1), childPages(id)); };
    const childResize = (id, s) => { const st = childState(id); st.size = s; st.page = 1; };
    // ---- AI 待执行任务导出/导入（跨环境补跑：无 AI 环境导出 prompt → 外部大模型执行 → 导入结果回填） ----
    const aiExportHref = computed(() => {
      // 勾选含 AI 任务时按所选作业导出；否则导出全部待执行
      const jobs = [...new Set(tasks.value
        .filter(t => selTasks.has(t.task_id) && t.task_type === "ai_analysis")
        .map(t => t.job_id))];
      return "/api/tasks/ai-export" + (jobs.length ? "?job_ids=" + jobs.join(",") : "");
    });
    const aiImporting = ref(false);
    async function importAi(ev) {
      const fs = ev.target.files;
      if (!fs || !fs.length) return;
      const fd = new FormData();
      for (const f of fs) fd.append("files", f);
      aiImporting.value = true;
      try {
        const r = await api("/api/tasks/ai-import", { method: "POST", body: fd });
        const fails = (r.results || []).filter(x => !x.ok);
        let msg = `导入完成：成功 ${r.ok}/${r.total}。`;
        if (fails.length) {
          msg += "\n失败明细：\n" + fails.map(x => `· ${x.file}（${x.job_id || "未识别"}）：${x.reason}`).join("\n");
        } else {
          msg += "作业已标记为 AI 已完成，可在结果页查看报告。";
        }
        await askConfirm(msg, { okText: "关闭", title: r.ok === r.total ? "✓ 导入成功" : "导入结果（部分失败）" });
        await load();
      } catch (e) { notify("导入失败: " + e.message, "error"); }
      finally { aiImporting.value = false; ev.target.value = ""; }
    }
    return { batches, standalone, openBatches, openJobs, q, tasksOf, typeText, statusText, fileName,
             durTask, durJob, durBatch,
             fBatches, fStandalone, pgBatches, pgJobs,
             toggle, toggleBatch, batchChildren, regen, delTask, fmtTime,
             childTotal, childPages, childPaged, childGo, childResize,
             selTasks, runAt, jobAllSel, toggleJobSel, batchRegen,
             aiExportHref, aiImporting, importAi,
             openTaskFiles, toggleTaskFiles, fileNameOf, fmtSize, taskZipUrl,
             open: (id) => emit("open", id), openBatch: (id) => emit("open-batch", id) };
  },
  template: `
  <div>
    <PageHeader title="任务管理" sub="对比完成后自动生成的产物任务（差异CSV导出 / AI分析）的统一重生成与清理入口" />
    <div class="card">
      <div class="toolbar tasks-toolbar">
        <div class="toolbar-row">
          <input class="search-input" v-model="q" placeholder="🔎 搜索任务（按批次/作业/文件/产物路径）" />
          <span class="toolbar-count">批次 {{ fBatches.length }} · 单文件作业 {{ fStandalone.length }} · 已选 {{ selTasks.size }} 项任务</span>
          <span class="toolbar-spacer"></span>
          <ListPager :page="pgBatches.page" :pages="pgBatches.pages" :total="pgBatches.total" :size="pgBatches.size"
                     @go="pgBatches.go" @resize="pgBatches.resize" />
        </div>
        <div class="toolbar-row">
          <input type="datetime-local" v-model="runAt" style="width:200px;" title="留空 = 立即执行；选择未来时间 = 定时执行" />
          <button class="mini-btn" @click="batchRegen" :disabled="!selTasks.size">⚡ 批量重新生成（差异CSV / AI分析）</button>
          <button class="mini-btn" @click="selTasks.clear()" :disabled="!selTasks.size">清空选择</button>
          <span class="toolbar-note">勾选作业后提交；填了时间则到点自动执行（重启后仍恢复）</span>
          <span class="toolbar-spacer"></span>
          <span class="toolbar-sep"></span>
          <span class="toolbar-group">
            <a class="mini-btn" :href="aiExportHref" download
               title="导出待执行 AI 分析任务的 prompt.md（勾选 AI 任务则仅导出所选作业，未勾选导出全部待执行）；可把 prompt 投喂外部大模型补跑后，用「导入 AI 分析结果」回填">⬇ 导出待执行 AI 任务</a>
            <label class="mini-btn" :class="{ disabled: aiImporting }"
                   title="导入外部大模型产出的 AI 分析结果（zip 或多个 .md）：按 task.json 或文件名中 8 位作业 id 匹配，回填后作业标记为 AI 已完成">⬆ 导入 AI 分析结果<input type="file" accept=".zip,.md" multiple style="display:none;" @change="importAi" :disabled="aiImporting" /></label>
          </span>
        </div>
      </div>
    </div>

    <div class="card" v-for="b in pgBatches.paged" :key="b.batch.batch_id">
      <div class="job-row batch-row" @click="toggleBatch(b.batch.batch_id)">
        <span class="jid">{{ b.batch.batch_id }}</span>
        <span class="badge-status" :class="b.status">{{ b.status }}</span>
        <span class="files">{{ b.batch.dir_a }} ↔ {{ b.batch.dir_b }}</span>
        <span class="group-badge" v-if="b.batch.label">🏷 {{ b.batch.label }}</span>
        <span class="meta-time">{{ fmtTime(b.batch.created_at) }}</span>
        <span class="count">共 {{ b.total_files }} 文件{{ b.batch.prepare_state === 'preparing' ? '（⏳ 建档中）' : '' }}</span>
        <span class="dur" :class="{ running: b.status==='running' }" v-if="durBatch(b)" title="批次执行耗时（首作业开始 → 末作业完成）">⏱ {{ durBatch(b) }}</span>
        <span class="row-actions" @click.stop>
          <button class="mini-btn" @click="openBatch(b.batch.batch_id)">批次详情</button>
          <button class="mini-btn" @click.stop="toggleBatch(b.batch.batch_id)">{{ openBatches.has(b.batch.batch_id) ? '收起 ▲' : '展开 ▼' }}</button>
        </span>
      </div>
      <template v-if="openBatches.has(b.batch.batch_id)">
        <template v-for="c in childPaged(b.batch.batch_id)" :key="c.job_id">
          <div class="job-row" style="padding-left:32px;" @click="toggle(openJobs, c.job_id)">
            <label class="sel-all" style="margin-left:0;margin-right:10px;" @click.stop title="选中该作业的差异CSV + AI分析任务"><input type="checkbox" :checked="jobAllSel(c.job_id)" @change="toggleJobSel(c.job_id)" /></label>
            <span class="jid">{{ (c.file_a||'').split(/[\\\\/]/).pop() }}</span>
            <span class="badge-status" :class="c.status">{{ c.status }}</span>
            <span class="dur" :class="{ running: c.status==='running' }" v-if="durJob(c)">⏱ {{ durJob(c) }}</span>
            <span class="row-actions" @click.stop>
              <button class="mini-btn" @click="open(c.job_id)">结果</button>
              <button class="mini-btn" v-if="tasksOf(c.job_id).length" @click.stop="toggle(openJobs, c.job_id)">{{ openJobs.has(c.job_id) ? '收起 ▲' : '展开 ▼' }}</button>
            </span>
          </div>
          <template v-if="openJobs.has(c.job_id)">
            <template v-for="t in tasksOf(c.job_id)" :key="t.task_id">
              <div class="job-row" style="padding-left:64px;">
                <span class="jid">{{ typeText(t) }}</span>
                <span class="badge-status" :class="t.status">{{ statusText(t) }}</span>
                <span class="files" :title="t.output_path">{{ t.output_path ? fileNameOf(t.output_path) : (t.error ? '✗ ' + t.error : '—') }}</span>
                <span class="group-badge" v-if="t.output_count > 1" title="每 2 万条一个文件">📦 {{ t.output_count }} 个文件</span>
                <span class="group-badge" v-if="t.trigger==='manual'">手动</span>
                <span class="group-badge" v-if="t.trigger==='batch'">批量</span>
                <span class="group-badge" v-if="t.scheduled_at>0 && t.status==='pending'">⏰ {{ fmtTime(t.scheduled_at) }} 执行</span>
                <span class="meta-time" v-if="t.finished_at">{{ fmtTime(t.finished_at) }}</span>
                <span class="dur" :class="{ running: t.status==='running' }" v-if="durTask(t)">⏱ {{ durTask(t) }}</span>
                <span class="row-actions">
                  <button class="mini-btn" v-if="t.output_count > 1" @click.stop="toggleTaskFiles(t.task_id)">{{ openTaskFiles.has(t.task_id) ? '收起 ▲' : '文件 ▼' }}</button>
                  <a class="mini-btn" v-if="t.output_count > 1" :href="taskZipUrl(t)" title="打包下载全部产物">📦 打包</a>
                  <button class="mini-btn" @click="regen(t.task_id)" :disabled="t.status==='running'">↻ 重新生成</button>
                  <button class="mini-btn danger" @click="delTask(t.task_id)">删除</button>
                </span>
              </div>
              <template v-if="openTaskFiles.has(t.task_id)">
                <div class="job-row" style="padding-left:96px;" v-for="f in (t.outputs || [])" :key="t.task_id + '-' + f.index">
                  <span class="jid">{{ f.name }}</span>
                  <span class="count">{{ fmtSize(f.size) }}</span>
                  <span v-if="!f.exists" class="count" style="color:var(--diff-bar);">✗ 文件不存在（可能已被清理）</span>
                  <span class="row-actions">
                    <a class="mini-btn" v-if="f.exists" :href="'/api/tasks/' + t.task_id + '/files/' + f.index">⬇ 下载</a>
                  </span>
                </div>
              </template>
            </template>
          </template>
        </template>
        <!-- 展开批次的子作业分页（默认 100/页） -->
        <div class="job-row" style="padding-left:32px;" v-if="childPages(b.batch.batch_id) > 1">
          <ListPager :page="childState(b.batch.batch_id).page" :pages="childPages(b.batch.batch_id)"
                     :total="childTotal(b.batch.batch_id)" :size="childState(b.batch.batch_id).size"
                     @go="(n) => childGo(b.batch.batch_id, n)" @resize="(s) => childResize(b.batch.batch_id, s)" />
        </div>
      </template>
    </div>

    <div class="card">
      <div class="card-head">🗂️ 单文件作业任务
        <div class="head-actions">
          <ListPager :page="pgJobs.page" :pages="pgJobs.pages" :total="pgJobs.total" :size="pgJobs.size"
                     @go="pgJobs.go" @resize="pgJobs.resize" />
        </div>
      </div>
      <div>
        <div class="empty" v-if="!fStandalone.length">无作业</div>
        <template v-for="j in pgJobs.paged" :key="j.job_id">
          <div class="job-row" @click="toggle(openJobs, j.job_id)">
            <label class="sel-all" style="margin-left:0;margin-right:10px;" @click.stop title="选中该作业的差异CSV + AI分析任务"><input type="checkbox" :checked="jobAllSel(j.job_id)" @change="toggleJobSel(j.job_id)" /></label>
            <span class="jid">{{ j.job_id }}</span>
            <span class="badge-status" :class="j.status">{{ j.status }}</span>
            <span class="files">{{ j.file_a }} ↔ {{ j.file_b }}</span>
            <span class="dur" :class="{ running: j.status==='running' }" v-if="durJob(j)">⏱ {{ durJob(j) }}</span>
            <span class="row-actions" @click.stop>
              <button class="mini-btn" @click="open(j.job_id)">结果</button>
              <button class="mini-btn" v-if="tasksOf(j.job_id).length" @click.stop="toggle(openJobs, j.job_id)">{{ openJobs.has(j.job_id) ? '收起 ▲' : '展开 ▼' }}</button>
            </span>
          </div>
          <template v-if="openJobs.has(j.job_id)">
            <template v-for="t in tasksOf(j.job_id)" :key="t.task_id">
              <div class="job-row" style="padding-left:32px;">
                <span class="jid">{{ typeText(t) }}</span>
                <span class="badge-status" :class="t.status">{{ statusText(t) }}</span>
                <span class="files" :title="t.output_path">{{ t.output_path ? fileNameOf(t.output_path) : (t.error ? '✗ ' + t.error : '—') }}</span>
                <span class="group-badge" v-if="t.output_count > 1" title="每 2 万条一个文件">📦 {{ t.output_count }} 个文件</span>
                <span class="group-badge" v-if="t.trigger==='manual'">手动</span>
                <span class="group-badge" v-if="t.trigger==='batch'">批量</span>
                <span class="group-badge" v-if="t.scheduled_at>0 && t.status==='pending'">⏰ {{ fmtTime(t.scheduled_at) }} 执行</span>
                <span class="meta-time" v-if="t.finished_at">{{ fmtTime(t.finished_at) }}</span>
                <span class="dur" :class="{ running: t.status==='running' }" v-if="durTask(t)">⏱ {{ durTask(t) }}</span>
                <span class="row-actions">
                  <button class="mini-btn" v-if="t.output_count > 1" @click.stop="toggleTaskFiles(t.task_id)">{{ openTaskFiles.has(t.task_id) ? '收起 ▲' : '文件 ▼' }}</button>
                  <a class="mini-btn" v-if="t.output_count > 1" :href="taskZipUrl(t)" title="打包下载全部产物">📦 打包</a>
                  <button class="mini-btn" @click="regen(t.task_id)" :disabled="t.status==='running'">↻ 重新生成</button>
                  <button class="mini-btn danger" @click="delTask(t.task_id)">删除</button>
                </span>
              </div>
              <template v-if="openTaskFiles.has(t.task_id)">
                <div class="job-row" style="padding-left:64px;" v-for="f in (t.outputs || [])" :key="t.task_id + '-' + f.index">
                  <span class="jid">{{ f.name }}</span>
                  <span class="count">{{ fmtSize(f.size) }}</span>
                  <span v-if="!f.exists" class="count" style="color:var(--diff-bar);">✗ 文件不存在（可能已被清理）</span>
                  <span class="row-actions">
                    <a class="mini-btn" v-if="f.exists" :href="'/api/tasks/' + t.task_id + '/files/' + f.index">⬇ 下载</a>
                  </span>
                </div>
              </template>
            </template>
          </template>
        </template>
      </div>
    </div>
  </div>`,
};

/* ---------- 根组件 ---------- */
/* ---------- 文本拆分：算符中文映射 ---------- */
const SPLIT_OPS = [
  { v: "eq", t: "等于（定值）" },
  { v: "contains", t: "包含" },
  { v: "prefix", t: "前缀（以…开头）" },
  { v: "suffix", t: "后缀（以…结尾）" },
  { v: "regex", t: "栏位正则" },
  { v: "range", t: "范围（起~止）" },
];
const OP_TEXT = { eq: "等于", contains: "包含", prefix: "以…开头", suffix: "以…结尾", regex: "匹配正则", range: "范围" };
function condText(c) { return "列" + c.col + " " + (OP_TEXT[c.op] || c.op) + " " + JSON.stringify(c.value); }
function ruleText(r) {
  const join = r.logic === "any" ? " 或 " : " 且 ";
  return (r.conditions || []).map(condText).join(join);
}

/* ---------- 文本拆分：配置编辑 + 输入 + 提交 ---------- */
const SplitPage = {
  props: ["editNick"],
  emits: ["open-split"],
  setup(props, { emit }) {
    const cfg = reactive({ nickname: "", delimiter: " | ", encoding: "auto",
                           trailer_prefix: "|||||", rules: [] });
    const inputs = reactive({ a_path: "", b_path: "" });
    const label = ref("");
    const savedList = ref([]);
    const pickNick = ref("");
    const busy = ref(false);
    const err = ref("");
    const ops = SPLIT_OPS;

    async function loadConfigs() {
      try { const r = await api("/api/split-configs"); savedList.value = r.configs || []; }
      catch (e) {}
    }
    onMounted(loadConfigs);

    function addRule() { cfg.rules.push({ name: "", logic: "all", conditions: [{ col: 1, op: "eq", value: "" }] }); }
    function removeRule(i) { cfg.rules.splice(i, 1); }
    function addCond(r) { r.conditions.push({ col: 1, op: "eq", value: "" }); }
    function removeCond(r, j) { r.conditions.splice(j, 1); }

    async function pickConfigByNick(nick) {
      if (!nick) return;
      try {
        const c = await api("/api/split-configs/get?nickname=" + encodeURIComponent(nick));
        cfg.nickname = c.nickname; cfg.delimiter = c.delimiter; cfg.encoding = c.encoding;
        cfg.trailer_prefix = c.trailer_prefix;
        cfg.rules = (c.rules || []).map(r => ({ ...r, logic: r.logic || "all" }));
        pickNick.value = nick; err.value = "";
      } catch (e) { err.value = e.message; }
    }
    async function pickConfig() { await pickConfigByNick(pickNick.value); }
    watch(() => props.editNick, (n) => pickConfigByNick(n), { immediate: true });

    async function saveConfig() {
      err.value = "";
      try {
        await jpost("/api/split-configs", {
          nickname: cfg.nickname, delimiter: cfg.delimiter, encoding: cfg.encoding,
          trailer_prefix: cfg.trailer_prefix, rules: cfg.rules });
        await loadConfigs();
        pickNick.value = cfg.nickname;
      } catch (e) { err.value = e.message; }
    }

    async function uploadTo(side, ev) {
      const file = ev.target.files[0]; if (!file) return;
      const fd = new FormData(); fd.append("files", file);
      try {
        const r = await api("/api/upload", { method: "POST", body: fd });
        if (r.files && r.files[0]) inputs[side + "_path"] = r.files[0].path;
      } catch (e) { err.value = e.message; }
    }

    async function submit() {
      err.value = "";
      const ins = {};
      if (inputs.a_path) ins.a = inputs.a_path;
      if (inputs.b_path) ins.b = inputs.b_path;
      if (!ins.a) { err.value = "A 区文件必填（B 区可选）"; return; }
      busy.value = true;
      try {
        const r = await jpost("/api/split", {
          inputs: ins,
          config: { nickname: cfg.nickname, delimiter: cfg.delimiter, encoding: cfg.encoding,
                    trailer_prefix: cfg.trailer_prefix, rules: cfg.rules },
          label: label.value });
        emit("open-split", r.job_id);
      } catch (e) { err.value = e.message; }
      finally { busy.value = false; }
    }

    return { cfg, inputs, label, savedList, pickNick, busy, err, ops,
             addRule, removeRule, addCond, removeCond, pickConfig, saveConfig, uploadTo, submit };
  },
  template: `
  <div>
    <PageHeader title="文本拆分" sub="按规则把输入文本拆成组（A 必填，B 可选），提交后生成拆分作业" />
    <div class="card">
      <div class="card-head">🪓 文本拆分 · 配置</div>
      <div class="card-body" style="padding:14px 18px;">
        <div class="field-row" style="display:flex;gap:12px;flex-wrap:wrap;align-items:flex-end;">
          <label class="field" style="flex:1;min-width:160px;"><span>配置昵称</span>
            <input v-model="cfg.nickname" placeholder="如 INCT0101-按险种拆分" /></label>
          <label class="field"><span>分隔符</span><input v-model="cfg.delimiter" /></label>
          <label class="field"><span>编码</span><input v-model="cfg.encoding" /></label>
          <label class="field"><span>尾部前缀</span><input v-model="cfg.trailer_prefix" /></label>
        </div>
        <div class="field-row" style="display:flex;gap:8px;align-items:flex-end;margin-top:8px;">
          <label class="field"><span>载入已存配置</span>
            <select v-model="pickNick">
              <option value="">—</option>
              <option v-for="c in savedList" :key="c.nickname" :value="c.nickname">{{ c.nickname }}</option>
            </select></label>
          <button class="btn ghost" @click="pickConfig">载入</button>
          <button class="btn ghost" @click="saveConfig">💾 保存配置</button>
        </div>

        <div style="margin-top:14px;">
          <div v-for="(r, i) in cfg.rules" :key="i" class="card" style="margin:8px 0;">
            <div class="card-body" style="padding:10px 14px;">
              <div style="display:flex;gap:8px;align-items:center;">
                <b>规则 {{ i + 1 }}</b>
                <input v-model="r.name" placeholder="组名（如 养老）" style="flex:1;" />
                <select v-model="r.logic" title="规则内多条件的组合方式">
                  <option value="all">全部满足（且）</option>
                  <option value="any">任一满足（或）</option>
                </select>
                <button class="mini-btn" @click="addCond(r)">+ 条件</button>
                <button class="mini-btn danger" @click="removeRule(i)">删规则</button>
              </div>
              <div v-for="(c, j) in r.conditions" :key="j"
                   style="display:flex;gap:6px;align-items:center;margin-top:6px;">
                <span>列</span>
                <input type="number" min="1" v-model.number="c.col" style="width:64px;" />
                <select v-model="c.op">
                  <option v-for="o in ops" :key="o.v" :value="o.v">{{ o.t }}</option>
                </select>
                <input v-model="c.value" placeholder="值 / 正则 / 起~止" style="flex:1;" />
                <button class="mini-btn danger" @click="removeCond(r, j)">×</button>
              </div>
            </div>
          </div>
          <button class="btn ghost" @click="addRule">+ 新增规则</button>
          <span class="hint" style="margin-left:10px;color:var(--muted);">规则内多条件可选「且/或」组合；多条规则按序求值，首条命中即归属，未命中归「其他」。可在【设置 → 拆分规则管理】查看与删除已存配置。</span>
        </div>
      </div>
    </div>

    <div class="card">
      <div class="card-head">📥 输入（A 必填，B 可选）</div>
      <div class="card-body" style="padding:14px 18px;">
        <label class="field"><span>A 路径</span>
          <input v-model="inputs.a_path" placeholder="服务器文件或目录路径（目录=拆分全部文件）" /></label>
        <input type="file" @change="uploadTo('a', $event)" style="margin:6px 0 12px;" />
        <label class="field"><span>B 路径（可选）</span>
          <input v-model="inputs.b_path" placeholder="服务器文件或目录路径（可留空）" /></label>
        <input type="file" @change="uploadTo('b', $event)" style="margin:6px 0 12px;" />
        <div class="hint" style="color:var(--muted);font-size:13px;">目录输入自动拆分目录下所有文件；压缩文件（.zip / .gz / .gz.日期后缀）自动解压后拆分，拆分结果按原压缩格式与命名在结果目录按组回生成。</div>
        <label class="field"><span>标签（可选，标注用途/来源）</span>
          <input v-model="label" placeholder="如：月结-按险种拆分" /></label>
        <div style="margin-top:10px;">
          <button class="btn" :disabled="busy" @click="submit">{{ busy ? '提交中…' : '开始拆分' }}</button>
        </div>
        <div v-if="err" class="err" style="color:var(--diff-bar);margin-top:10px;">{{ err }}</div>
      </div>
    </div>
  </div>`,
};

/* ---------- 文本拆分结果页 ---------- */
const SplitResultView = {
  props: ["jobId"],
  emits: ["back"],
  setup(props, { emit }) {
    const meta = ref(null);
    const opened = reactive({});   // key `${side}:${group}` -> {rows, total}
    let timer = null; let stopped = false;

    async function load() {
      try {
        const r = await api("/api/split-jobs/" + props.jobId);
        meta.value = r.meta;
        if (meta.value && meta.value.status === "done" && !regen.value) loadRegen();
      } catch (e) {}
      if (!stopped && meta.value && !["done", "error"].includes(meta.value.status))
        timer = setTimeout(load, 1500);
    }
    onMounted(load);

    async function openGroup(side, group) {
      const key = side + ":" + group;
      if (opened[key]) { delete opened[key]; return; }
      try {
        const r = await api("/api/split-jobs/" + props.jobId + "/rows?side=" + side
                            + "&group=" + encodeURIComponent(group) + "&offset=0&limit=200");
        opened[key] = { rows: r.rows, total: r.total };
      } catch (e) { notify(e.message, "error"); }
    }
    const isOpen = (side, group) => !!opened[side + ":" + group];
    const exportUrl = (fmt, bucket) => "/api/split-jobs/" + props.jobId + "/export?fmt=" + fmt
        + (bucket ? "&bucket=" + bucket : "");
    const regen = ref(null);   // 重生成压缩文件清单 [{side, group, name, size}]
    async function loadRegen() {
      try { regen.value = (await api("/api/split-jobs/" + props.jobId + "/regen")).files || []; }
      catch (e) {}
    }

    return { meta, opened, openGroup, isOpen, exportUrl, regen, loadRegen, ruleText, fmtTime,
             sides: ["a", "b"], back: () => emit("back") };
  },
  template: `
  <div v-if="meta">
    <PageHeader back-text="返回作业列表" @back="back" title="拆分结果">
      <template #meta>
        <span class="jid">{{ meta.job_id }}</span>
        <span class="group-badge" v-if="meta.label" :title="meta.label">🏷 {{ meta.label }}</span>
        <span class="badge-status" :class="meta.status">{{ meta.status }}</span>
        <span v-if="meta.key_warning" class="badge-keywarn" title="主键配置在新旧文本中存在重复键，无法唯一定位记录，该对比配置需要重检">⚠ 主键重复·配置需重检</span>
      </template>
    </PageHeader>
    <div class="card">
      <div class="card-head">🪓 拆分概览</div>
      <div class="card-body" style="padding:12px 18px;">
        <div v-if="meta.error" class="err" style="color:var(--diff-bar);">{{ meta.error }}</div>
        <div><b>拆分规则：</b></div>
        <ul>
          <li v-for="(r, i) in (meta.config||{}).rules" :key="i">
            <b>{{ r.name }}</b>：{{ ruleText(r) }}
          </li>
          <li>其他：以上规则均未命中的记录</li>
        </ul>
        <div style="margin-top:8px;">
          <a class="btn ghost" :href="exportUrl('zip','matched')">⬇ 符合条件文本(zip)</a>
          <a class="btn ghost" :href="exportUrl('zip','other')">⬇ 不符合条件文本(zip)</a>
          <a class="btn ghost" :href="exportUrl('zip')">⬇ 导出各组文本(zip)</a>
          <a class="btn ghost" :href="exportUrl('xlsx')">⬇ 导出汇总(xlsx)</a>
        </div>
      </div>
    </div>

    <div class="card" v-if="regen && regen.length">
      <div class="card-head">🗜 重生成压缩文件（按原压缩格式与命名）</div>
      <div class="card-body" style="padding:12px 18px;">
        <div style="margin-bottom:8px;">
          <a class="btn ghost" :href="'/api/split-jobs/' + jobId + '/regen.zip'">⬇ 打包下载全部</a>
        </div>
        <div class="job-row" v-for="(f, i) in regen" :key="i">
          <span class="jid">{{ f.side.toUpperCase() }}/{{ f.group }}/{{ f.name }}</span>
          <span class="count">{{ f.size }} 字节</span>
          <a class="mini-btn" :href="'/api/split-jobs/' + jobId + '/regen.zip'" title="打包下载（保留目录结构）">⬇</a>
        </div>
        <div class="hint" style="color:var(--muted);font-size:13px;">压缩源按原压缩格式/命名逐组回生成；未命中任何记录的组不生成文件。</div>
      </div>
    </div>

    <template v-for="side in sides" :key="side">
      <div class="card" v-if="meta.summary && meta.summary[side]">
      <div class="card-head">输入 {{ side.toUpperCase() }} · 共 {{ meta.summary[side].total }} 行
        · trailer {{ meta.summary[side].trailer }} 行</div>
      <div>
        <div class="job-row" v-for="g in meta.summary[side].groups" :key="g.name"
             @click="openGroup(side, g.name)">
          <span class="jid">{{ g.name }}</span>
          <span class="count">{{ g.count }} 条</span>
          <span class="meta-time">{{ isOpen(side, g.name) ? '▲ 收起' : '▼ 查看' }}</span>
        </div>
        <template v-for="g in meta.summary[side].groups" :key="g.name + '-body'">
          <div v-if="isOpen(side, g.name)" class="saved-content"
               style="white-space:pre-wrap;padding:8px 14px;max-height:320px;overflow:auto;">
            <div v-if="opened[side + ':' + g.name].total > opened[side + ':' + g.name].rows.length"
                 style="color:var(--muted);">（仅展示前 {{ opened[side + ':' + g.name].rows.length }} / {{ opened[side + ':' + g.name].total }} 行，完整请导出）</div>
            <div v-for="(ln, k) in opened[side + ':' + g.name].rows" :key="k">{{ ln }}</div>
          </div>
        </template>
      </div>
      </div>
    </template>
  </div>
  <div v-else class="empty">加载中…</div>`,
};

/* 报表对比（header 模板核对） */
const REPORT_STATUS = { pending: "待开始", running: "进行中", done: "已完成", error: "失败", stopped: "已终止" };

/**
 * 字符标尺（普通文本比对行明细）：每 1 字符一格的刻度条——1、5、10…间隔位置显示数字
 * （数字右端对齐到刻度），其余为短竖线（CSS 渐变绘制，零 DOM）；光标在同一刻度上停留
 * 超过 2 秒浮出「第 N 位」提示。随所在 .cv 横向滚动，与正文列精确对齐（同字体 1ch 步进）。
 */
const CharRuler = {
  props: { len: { type: Number, default: 0 } },
  setup(props) {
    const tip = ref(null); // { x, y, pos }（视口坐标，fixed 定位）
    let cur = -1, timer = null;
    const ticks = computed(() => {
      const out = [];
      for (let p = 1; p <= props.len; p++) {
        if (p === 1 || p % 5 === 0) out.push(p);
      }
      return out;
    });
    function charWidth(el) {
      const probe = el.querySelector(".rt-probe");
      return probe ? probe.offsetWidth : 0;
    }
    function onMove(e) {
      const el = e.currentTarget;
      const w = charWidth(el);
      if (!w) return;
      const r = el.getBoundingClientRect();
      const pos = Math.min(props.len, Math.max(1, Math.floor((e.clientX - r.left) / w) + 1));
      if (pos !== cur) {
        cur = pos;
        clearTimeout(timer);
        tip.value = null;
        timer = setTimeout(() => {
          const rr = el.getBoundingClientRect();
          tip.value = { x: rr.left + (cur - 1) * w + w / 2, y: rr.top - 4, pos: cur };
        }, 2000);
      }
    }
    function onLeave() {
      clearTimeout(timer);
      cur = -1;
      tip.value = null;
    }
    onBeforeUnmount(() => clearTimeout(timer));
    return { tip, ticks, onMove, onLeave };
  },
  template: `
  <div class="cruler" @mousemove="onMove" @mouseleave="onLeave" :style="{ minWidth: len + 'ch' }">
    <span class="rt-probe" aria-hidden="true"></span>
    <span v-for="p in ticks" :key="p" class="rt-num" :class="{ first: p === 1 }"
          :style="{ left: 'calc(' + (p - 1) + 'ch)' }">{{ p }}</span>
    <span v-if="tip" class="cruler-tip" :style="{ left: tip.x + 'px', top: tip.y + 'px' }">第 {{ tip.pos }} 位</span>
  </div>`,
};

/* 报表行渲染：业务行按栏位双栏对照（差异栏位字符级高亮），表头/表尾整行对照。 */
const ReportRowRec = {
  components: { CharRuler },
  props: ["row", "sourceA", "sourceB", "section", "fieldNames", "monitorMap", "join"],
  setup(props) {
    const isOpen = ref(false); // 条目一律默认收起，点击展开（含表头/表尾块）
    const { rootRef } = useScrollSync(); // A/B 两侧 .cv 横向滚动联动
    const toggle = () => { isOpen.value = !isOpen.value; };
    // 整行原貌（报表业务行 a_raw/b_raw；折行记录含 \n，单格整体渲染）优先，缺省回退栏位切分；
    // 单侧缺失（仅对方有）不得回填对侧内容——B 侧必须显示「无此行」
    const aDisp = computed(() => props.row.a_raw != null ? [props.row.a_raw]
        : props.row.status === 'unmatched_b' ? [] : (props.row.a_cols || []));
    const bDisp = computed(() => props.row.b_raw != null ? [props.row.b_raw]
        : props.row.status === 'unmatched_a' ? []
        : (props.row.b_cols || props.row.a_cols || []));
    const maxLen = computed(() => Math.max(aDisp.value.length, bDisp.value.length, 1));
    const isLine = computed(() => maxLen.value === 1); // 整行对照（表头/表尾物理行 + 表体整行模式）
    const isFolded = computed(() => (props.row.a_raw || props.row.b_raw || "").includes("\n"));
    const diffSet = computed(() => new Set(props.row.diff_cols || []));
    const hlSet = computed(() => { const s = new Set(props.row.diff_cols || []); for (const d of linkDiffSetOf(props.row)) s.add(d); return s; });
    const linkHints = computed(() => linkHintsOf(props.row));
    const showLcol = computed(() => isLine.value && props.section === 'data'
        && props.row.status === 'diff' && diffSet.value.size > 0); // 差异栏位左列仅业务区展示（外联差异不入左列）
    // 差异位标签：折行记录/表头表尾块差异位 = 物理行号「第N行」；业务行 = 导出映射「列号·列名」；
    // 关注栏位（字段类型 1~4）加 [X-YYYY] 前缀（需求 1.3）
    const colName = (c) => ((props.fieldNames || [])[c]) || ('栏位' + (c + 1));
    const monitorPrefix = (c) => {
      const f = (props.monitorMap || {})[c + 1];
      return (f && f.field_type >= 1 && f.field_type <= 4) ? "[" + f.field_type + "-" + (f.type_label || "") + "]" : "";
    };
    const colLabel = (c) => {
      const base = isFolded.value ? '第' + (c + 1) + '行' : (c + 1) + '·' + colName(c);
      return monitorPrefix(c) + base;
    };
    const diffLabelText = computed(() => (props.row.diff_cols || []).map(colLabel).join(', '));
    function segs(side, i) {
      if (!hlSet.value.has(i)) {
        return [{ text: (side === "a" ? aDisp.value : bDisp.value)[i] || "", cls: "" }];
      }
      const a = aDisp.value[i] || "";
      const b = bDisp.value[i] || "";
      return segments(side === "a" ? a : b, computeOpcodes(a, b), side);
    }
    function statusLabel(s) {
      const a = props.sourceA || "A", b = props.sourceB || "B";
      return { equal: "完全匹配", diff: "部分匹配", unmatched_a: "仅" + a + "有", unmatched_b: "仅" + b + "有" }[s] || s;
    }
    // 表头/表尾块：整块单柄横向滚动（格内容不再各自出滚动条，天然两侧联动）；
    // 业务行/折行的 A、B 格各自滚动，经 useScrollSync 跨侧联动（拖任一侧，另一侧同步）
    const isBlock = computed(() => props.section === 'header' || props.section === 'footer');
    // 普通文本比对（section=line）整行对照：行内容上方显示字符标尺
    const showRuler = computed(() => isLine.value && props.section === 'line');
    const rulerLen = computed(() => Math.max(((aDisp.value[0] || '') + '').length,
                                             ((bDisp.value[0] || '') + '').length));
    const lkDiffSet = computed(() => linkDiffSetOf(props.row));
    return { isOpen, rootRef, toggle, maxLen, isLine, isFolded, isBlock, showLcol, diffSet, hlSet, lkDiffSet, segs, statusLabel, aDisp, bDisp, colName, colLabel, diffLabelText, showRuler, rulerLen, linkHints };
  },
  template: `
  <div class="rec" ref="rootRef" :class="['s-' + row.status, isOpen ? 'open' : '']">
    <div class="rec-head" @click="toggle">
      <span class="caret">▶</span>
      <span class="key">{{ (row.key || '').split(String.fromCharCode(31)).join(':') }}<template v-if="isBlock && maxLen > 1">（1~{{ maxLen }}行）</template></span>
      <span class="tag" :class="row.status">{{ statusLabel(row.status) }}</span>
      <span class="meta" v-if="row.status==='diff' && row.diff_cols && row.diff_cols.length">{{ showLcol ? '差异栏位: ' + diffLabelText : '内容存在差异' }}</span>
      <span v-for="(h, hi) in linkHints" :key="'lh' + hi" class="join-mark link-tag" :class="h.cls" :title="h.title">{{ h.text }}</span>
    </div>
    <div class="rec-body" :class="{ hscroll: isBlock }" v-if="isOpen">
      <div class="recgrid" :class="[{ 'with-lcol': showLcol }, { hblock: isBlock }]">
        <template v-if="isLine">
          <div class="ghdr lcol-head" v-if="showLcol">差异栏位</div>
          <div class="ghdr">{{ sourceA || 'A' }}<span class="absent-note" v-if="!aDisp.length"> · 无此行</span></div>
          <div class="ghdr">{{ sourceB || 'B' }}<span class="absent-note" v-if="!bDisp.length"> · 无此行</span></div>
          <div class="lcol" v-if="showLcol">
            <span class="lcol-item" v-for="c in row.diff_cols" :key="c" :title="colName(c)">{{ colLabel(c) }}</span>
          </div>
          <div class="gcell col-a" :class="{ diff: hlSet.has(0), 'link-diff': lkDiffSet.has(0) }">
            <span class="cv"><CharRuler v-if="showRuler && rulerLen" :len="rulerLen" /><span v-for="(s,si) in segs('a', 0)" :key="si" :class="s.cls">{{ s.text }}</span></span>
          </div>
          <div class="gcell col-b" :class="{ diff: hlSet.has(0), 'link-diff': lkDiffSet.has(0) }">
            <span class="cv"><CharRuler v-if="showRuler && rulerLen" :len="rulerLen" /><span v-for="(s,si) in segs('b', 0)" :key="si" :class="s.cls">{{ s.text }}</span></span>
          </div>
        </template>
        <template v-else>
          <div class="ghdr">{{ sourceA || 'A' }}<span class="absent-note" v-if="!aDisp.length"> · 无此行</span></div>
          <div class="ghdr">{{ sourceB || 'B' }}<span class="absent-note" v-if="!bDisp.length"> · 无此行</span></div>
          <template v-for="i in maxLen" :key="i">
            <div class="gcell col-a" :class="{ diff: hlSet.has(i-1), 'link-diff': lkDiffSet.has(i-1) }">
              <template v-if="aDisp.length"><span class="ci">{{ i }}</span><span class="cv"><span v-if="aDisp[i-1] === undefined" class="absent-note">（无此行）</span><span v-else v-for="(s,si) in segs('a', i-1)" :key="si" :class="s.cls">{{ s.text }}</span></span></template>
            </div>
            <div class="gcell col-b" :class="{ diff: hlSet.has(i-1), 'link-diff': lkDiffSet.has(i-1) }">
              <template v-if="bDisp.length"><span class="ci">{{ i }}</span><span class="cv"><span v-if="bDisp[i-1] === undefined" class="absent-note">（无此行）</span><span v-else v-for="(s,si) in segs('b', i-1)" :key="si" :class="s.cls">{{ s.text }}</span></span></template>
            </div>
          </template>
        </template>
      </div>
    </div>
  </div>`,
};

/* 报表分区面板：懒加载分页读取某一 section/zone（base 可换 custom-jobs 等同构端点）。 */
const ReportZone = {
  components: { ReportRowRec },
  props: ["jobId", "section", "zone", "title", "tone", "defaultOpen", "sourceA", "sourceB", "base", "fieldNames", "monitorMap", "initialTotal", "join"],
  setup(props) {
    const apiBase = computed(() => props.base || "report-jobs");
    const open = ref(!!props.defaultOpen);
    const rows = ref([]); const total = ref(props.initialTotal != null ? Number(props.initialTotal) || 0 : 0);
    const page = ref(1); const pageSize = ref(20);
    const loading = ref(false);
    async function loadPage(p) {
      loading.value = true;
      try {
        const off = (p - 1) * pageSize.value;
        const r = await api(`/api/${apiBase.value}/${props.jobId}/result?section=${props.section}&zone=${props.zone}&offset=${off}&limit=${pageSize.value}`);
        rows.value = r.rows || []; total.value = r.total || 0; page.value = p;
      } catch (e) {} finally { loading.value = false; }
    }
    // 收起态即时显示实际数量：仅取 total（limit=1），不拉明细行
    async function loadCount() {
      try {
        const r = await api(`/api/${apiBase.value}/${props.jobId}/result?section=${props.section}&zone=${props.zone}&offset=0&limit=1`);
        total.value = r.total || 0;
      } catch (e) {}
    }
    function ensureOpen() { if (open.value && !rows.value.length && !loading.value) loadPage(1); }
    function toggle() { open.value = !open.value; if (open.value) ensureOpen(); }
    onMounted(() => {
      if (open.value) ensureOpen();               // 默认展开的分区挂载即加载
      else if (props.initialTotal == null) loadCount(); // 收起且无预估数量：轻量请求取 total
    });
    const totalPages = computed(() => Math.max(1, Math.ceil(total.value / pageSize.value)));
    return { open, toggle, ensureOpen, rows, total, page, totalPages, loadPage, loading };
  },
  template: `
  <div class="zone" :class="tone">
    <div class="zone-head" @click="toggle">
      <span class="bar"></span><span class="title">{{ title }}</span>
      <span class="count">{{ total }}</span>
      <span class="caret2">{{ open ? '▾' : '▸' }}</span>
    </div>
    <div class="zone-body" v-if="open">
      <div class="empty" v-if="!loading && !rows.length">（无记录）</div>
      <ReportRowRec v-for="r in rows" :key="r.key + r.status" :row="r" :sourceA="sourceA" :sourceB="sourceB" :section="section" :field-names="fieldNames" :monitor-map="monitorMap" :cond-tips="condTips" :join="join" />
      <div class="zone-pager" v-if="total > pageSize" @click.stop>
        <button class="mini-btn" :disabled="page<=1" @click="loadPage(page-1)">上一页</button>
        <span>{{ page }} / {{ totalPages }}</span>
        <button class="mini-btn" :disabled="page>=totalPages" @click="loadPage(page+1)">下一页</button>
      </div>
    </div>
  </div>`,
};

/* 【报表对比】首页：路径对比 / 上传文件对比（模板路径或 .header 文件）。批次结果统一在作业列表查看。 */
const ReportPage = {
  emits: ["open-batch"],
  setup(props, { emit }) {
    const mode = ref("path");
    const form = reactive({ template_path: "", dir_a: "", dir_b: "", label: "", source_a: "", source_b: "" });
    const up = reactive({ files_a: [], files_b: [], files_tpl: [] });
    const busy = ref(false); const err = ref("");
    function onFiles(ev, target) { up[target] = Array.from(ev.target.files); }
    async function submitPath() {
      err.value = "";
      if (!form.dir_a || !form.dir_b) { err.value = "请填写数据文本路径 A / B"; return; }
      busy.value = true;
      try {
        const r = await jpost("/api/report-compare", {
          template_path: form.template_path || null, dir_a: form.dir_a, dir_b: form.dir_b, label: form.label || null,
          source_a: form.source_a || null, source_b: form.source_b || null,
        });
        emit("open-batch", r.batch_id);
      } catch (e) { err.value = e.message; } finally { busy.value = false; }
    }
    async function submitUpload() {
      err.value = "";
      if (!up.files_a.length || !up.files_b.length) { err.value = "请选择 A / B 两侧报表文件"; return; }
      busy.value = true;
      try {
        const fd = new FormData();
        up.files_a.forEach(f => fd.append("files_a", f));
        up.files_b.forEach(f => fd.append("files_b", f));
        up.files_tpl.forEach(f => fd.append("files_tpl", f));
        const r = await api("/api/report-compare/upload", { method: "POST", body: fd });
        const r2 = await jpost("/api/report-compare", {
          template_path: r.template_dir || null, dir_a: r.dir_a, dir_b: r.dir_b, label: form.label || null,
          source_a: form.source_a || null, source_b: form.source_b || null,
        });
        emit("open-batch", r2.batch_id);
      } catch (e) { err.value = e.message; } finally { busy.value = false; }
    }
    return { mode, form, up, busy, err, submitPath, submitUpload, onFiles, REPORT_STATUS, fmtTime };
  },
  template: `
  <div>
    <PageHeader title="报表对比" sub="基于 header 模板核对报表文件（表头 / 业务内容 / 表尾 三分区对照）" />
    <div class="card">
      <div class="card-head">🧾 新建报表对比（基于 header 模板核对）</div>
      <div class="card-body">
        <div class="star-filter" style="margin-bottom:12px;">
          <button :class="{active: mode==='path'}" @click="mode='path'">📁 设置比对路径</button>
          <button :class="{active: mode==='upload'}" @click="mode='upload'">⬆ 上传文件对比</button>
        </div>
        <div class="form-grid single">
          <label class="field">模板路径（目录或单个 .header 模板文件；留空则在数据目录旁查找 &lt;文件名去扩展名&gt;.header）
            <input v-if="mode==='path'" v-model="form.template_path" placeholder="如 O:\\Data\\templates 或 O:\\Data\\01.CORD900U.header" spellcheck="false" />
            <input v-else type="file" multiple accept=".header" @change="onFiles($event,'files_tpl')" />
          </label>
          <label class="field">数据文本路径 A（旧）
            <input v-if="mode==='path'" v-model="form.dir_a" placeholder="如 O:\\CodeRepos\\ExampleData" spellcheck="false" />
            <input v-else type="file" multiple @change="onFiles($event,'files_a')" />
          </label>
          <label class="field">数据文本路径 B（新）
            <input v-if="mode==='path'" v-model="form.dir_b" placeholder="如 O:\\Data\\reports_new" spellcheck="false" />
            <input v-else type="file" multiple @change="onFiles($event,'files_b')" />
          </label>
          <label class="field">批次标签（可选，显示在批次任务中）
            <input v-model="form.label" placeholder="如 2026-07-10 夜批量核对" />
          </label>
          <label class="field">A 来源名称（可选，替代“A”显示于监测表/总结报告）
            <input v-model="form.source_a" placeholder="默认 A，如 旧线/IBM" />
          </label>
          <label class="field">B 来源名称（可选，替代“B”显示于监测表/总结报告）
            <input v-model="form.source_b" placeholder="默认 B，如 新线/X86" />
          </label>
        </div>
        <div class="btn-row" style="margin-top:10px;">
          <button v-if="mode==='path'" class="btn primary" :disabled="busy" @click="submitPath">{{ busy ? '提交中…' : '开始报表核对' }}</button>
          <button v-else class="btn primary" :disabled="busy" @click="submitUpload">{{ busy ? '上传并对比中…' : '上传并开始报表核对' }}</button>
          <span class="count" style="align-self:center;">两目录按文件名配对非 header 文件；昵称取列名映射（#占位符通配）；主键/跳过栏位按昵称从 conf 规则读取（未命中按整行对比）</span>
        </div>
        <div class="error-box" v-if="err">{{ err }}</div>
      </div>
    </div>
  </div>`,
};

/* 报表批次详情：总览 + 子作业（昵称/文件名/条数/差异统计）+ 导出明细 Excel。 */
const ReportBatchView = {
  emits: ["open", "back", "summary"],
  props: { batchId: [String, Number], backText: { type: String, default: "返回报表对比" } },
  setup(props, { emit }) {
    const ov = ref(null); const q = ref(""); let timer = null; let stopped = false;
    async function load() {
      if (stopped) return;
      try {
        ov.value = await api("/api/batches/" + props.batchId);
        const running = (ov.value.children || []).some(c => c.status === "pending" || c.status === "running");
        if (running) timer = setTimeout(load, 2000);
      } catch (e) {}
    }
    onMounted(load);
    const children = computed(() => {
      const ql = q.value.trim().toLowerCase();
      let list = (ov.value && ov.value.children) || [];
      return !ql ? list : list.filter(c =>
        ((c.label || "") + baseName2(c.file_a)).toLowerCase().includes(ql));
    });
    const exportHref = computed(() => "/api/report-batches/" + props.batchId + "/export-detail");
    // 子报表分页 lazy load（默认 100/页）
    const pgChildren = usePager(() => children.value, 100);
    watch(q, () => pgChildren.reset());
    async function editLabel() {
      const cur = (ov.value && ov.value.batch && ov.value.batch.label) || "";
      const v = await askInput({ title: "设置批次标签", message: "留空即清除标签", value: cur, placeholder: "标签内容" });
      if (v === null) return;
      try { await jpost("/api/batches/" + props.batchId + "/label", { label: v });
            if (ov.value && ov.value.batch) ov.value.batch.label = v; }
      catch (e) { notify(e.message, "error"); }
    }
    function baseName2(p) { return (p || "").split(/[\\/]/).pop(); }
    // 需求①别名：批次级来源名（子作业首个非默认 source_a/source_b 生效，缺省 A/B）
    const srcA = computed(() => {
      for (const c of (ov.value && ov.value.children) || []) {
        const s = (c.config || {}).source_a;
        if (s && s !== "A") return s;
      }
      return "A";
    });
    const srcB = computed(() => {
      for (const c of (ov.value && ov.value.children) || []) {
        const s = (c.config || {}).source_b;
        if (s && s !== "B") return s;
      }
      return "B";
    });
    return { ov, q, children, pgChildren, exportHref, fmtTime, baseName: baseName2, editLabel, REPORT_STATUS, srcA, srcB,
             open: (id) => emit("open", id), goBack: () => emit("back") };
  },
  template: `
  <div v-if="ov">
    <PageHeader :back-text="backText" @back="goBack" title="报表对比批次">
      <template #meta>
        <span class="jid">{{ ov.batch.batch_id }}</span>
        <span class="group-badge" v-if="ov.batch.label">🏷 {{ ov.batch.label }}</span>
        <button class="mini-btn" @click="editLabel">{{ ov.batch.label ? '改标签' : '加标签' }}</button>
        <span class="badge-status" :class="ov.status">{{ REPORT_STATUS[ov.status] || ov.status }}</span>
      </template>
      <template #actions>
        <button class="mini-btn" @click="$emit('summary')"
                title="打开批次情况总结（概览 / 偏离度 Top / 关注字段监测，可下载 HTML）">📋 批次情况总结</button>
        <a class="mini-btn" :href="exportHref"
           title="Sheet1 报表对比总览（昵称/文件名/总条数/差异统计/条数核对），Sheet2 差异明细">⬇ 导出明细 Excel</a>
      </template>
    </PageHeader>
    <div class="card">
      <div class="card-head">🧾 批次概况</div>
      <div class="card-body">
        <div class="summary-metrics">
          <div class="metric total"><div class="num">{{ ov.total_files }}</div><div class="lbl">报表数</div></div>
          <div class="metric diff"><div class="num">{{ ov.diff_files }}</div><div class="lbl">存在差异</div></div>
          <div class="metric"><div class="num">{{ ov.done }}</div><div class="lbl">已完成</div></div>
        </div>
        <div style="margin-top:12px;font-size:12px;color:var(--text-soft);">
          {{ srcA }}：{{ ov.batch.dir_a }}<br/>{{ srcB }}：{{ ov.batch.dir_b }}<br/>{{ ov.batch.config_source }}
        </div>
        <div v-if="ov.batch.no_rule_files && ov.batch.no_rule_files.length" class="no-rule" style="margin-top:10px;">
          ⚠ 未配对（{{ srcB }} 侧无同名文件）：<FoldHint :text="ov.batch.no_rule_files.join('、')" />
        </div>
      </div>
    </div>
    <!-- 关注字段监测（昵称命中才有内容；批次运行中显示等待） -->
    <DiscardCard :batch-id="ov.batch.batch_id" />
    <div class="card">
      <div class="card-head">📄 报表核对结果（点击查看单报表详情）
        <div class="head-actions">
          <ListPager :page="pgChildren.page" :pages="pgChildren.pages" :total="pgChildren.total" :size="pgChildren.size"
                     @go="pgChildren.go" @resize="pgChildren.resize" />
        </div>
      </div>
      <div class="card-body" style="padding:12px 18px;">
        <div class="field"><input v-model="q" placeholder="🔎 按昵称 / 文件名模糊搜索" /></div>
      </div>
      <div>
        <div class="empty" v-if="!children.length">无匹配报表</div>
        <div class="job-row" v-for="c in pgChildren.paged" :key="c.job_id" @click="open(c.job_id)">
          <span class="nick-badge">{{ (c.config||{}).nickname || c.label }}</span>
          <span class="jid">{{ baseName(c.file_a) }}</span>
          <span class="badge-status" :class="c.status">{{ REPORT_STATUS[c.status] || c.status }}</span>
          <span v-if="c.error" class="count" style="color:var(--diff-bar);" :title="c.error">✗ {{ c.error }}</span>
          <span class="count" v-else-if="c.summary">
            条数 {{ c.summary.equal + c.summary.diff + c.summary.only_a }}↔{{ c.summary.equal + c.summary.diff + c.summary.only_b }} ·
            匹配 {{ c.summary.equal }} · 部分匹配 <b style="color:var(--diff-bar)">{{ c.summary.diff }}</b> ·
            仅{{ srcA }} {{ c.summary.only_a }} / 仅{{ srcB }} {{ c.summary.only_b }}
          </span>
        </div>
      </div>
    </div>
  </div>
  <div v-else class="loading">加载中…</div>`,
};

/* 还原视图：按段重建两侧报表原貌（报表头 + 格式化记录[折行已消除，一条一行] + 报表尾），
   A/B 两侧分列，任一侧纵向/横向滚动另一侧同步（联动观看）。 */
const ReportRestoreOverlay = {
  props: ["jobId", "sourceA", "sourceB"],
  emits: ["close"],
  setup(props, { emit }) {
    const data = ref(null); const loading = ref(true); const err = ref("");
    const paneA = ref(null); const paneB = ref(null);
    let lock = false;
    let jumping = false; // 差异定位引发的程序化滚动（期间不重置定位游标）
    // 任一侧滚动 → 另一侧同步到相同 scrollTop / scrollLeft；rAF 内互斥，防程序化滚动回环
    function onScroll(src, dst) {
      if (src === paneA.value && !jumping) diffIdx.value = -1; // 用户手动滚动：重置差异定位游标
      if (lock || !src || !dst) return;
      lock = true;
      dst.scrollTop = src.scrollTop;
      dst.scrollLeft = src.scrollLeft;
      requestAnimationFrame(() => { lock = false; });
    }
    async function load() {
      loading.value = true; err.value = "";
      try { data.value = await api(`/api/report-jobs/${props.jobId}/restore`); }
      catch (e) { err.value = e.message; }
      finally { loading.value = false; }
    }
    const onKey = (e) => { if (e.key === "Escape") emit("close"); };
    onMounted(() => { load(); window.addEventListener("keydown", onKey); });
    onBeforeUnmount(() => window.removeEventListener("keydown", onKey));
    const segs = computed(() => (data.value && data.value.segments) || []);
    const lineCount = (sd) => (sd && sd.present ? sd.header.length + sd.records.length + sd.footer.length : 0);
    // 段块高度取两侧行数较大者（含段标题行）：两侧行数不同也保持段与段上下对齐
    const segHeight = (sg) => (Math.max(lineCount(sg.a), lineCount(sg.b)) + 1) * 20;
    const totalRecords = (side) => segs.value.reduce((n, sg) => n + (sg[side] && sg[side].present ? sg[side].records.length : 0), 0);
    // 差异统计（按侧计记录数）：mark 与对比结果一致 equal / diff / only_a / only_b
    const markStats = computed(() => {
      const s = { a: { diff: 0, only: 0 }, b: { diff: 0, only: 0 } };
      for (const sg of segs.value) for (const k of ["a", "b"]) {
        const side = sg[k];
        if (!side || !side.present) continue;
        for (const r of side.records) {
          if (r.mark === "diff") s[k].diff++;
          else if (r.mark === "only_a" || r.mark === "only_b") s[k].only++;
        }
      }
      return s;
    });
    const diffTotal = computed(() => markStats.value.a.diff + markStats.value.a.only
        + markStats.value.b.diff + markStats.value.b.only);
    // 上/下一处差异：从当前位置往下/往上找第一条差异记录（越过末/首处则回到首/末处），只在 A 侧面板内定位，
    // B 侧由滚动联动同步（两侧段块等高对齐）
    const DIFF_SEL = ".rs-line.rec.diff, .rs-line.rec.only_a, .rs-line.rec.only_b";
    const diffIdx = ref(-1); // 上次定位到的差异序号；-1 = 未定位（按当前滚动位置就近取）
    const diffEls = () => (paneA.value ? [...paneA.value.querySelectorAll(DIFF_SEL)] : []);
    function jumpTo(el) {
      jumping = true;
      paneA.value.scrollTop = Math.max(0, el.offsetTop - paneA.value.clientHeight / 3);
      requestAnimationFrame(() => { jumping = false; });
    }
    // 游标在位时按序号前后移动（首尾循环）；未定位时按当前滚动位置往下/往上就近取
    function stepDiff(delta) {
      const pane = paneA.value; const els = diffEls();
      if (!pane || !els.length) return;
      let idx;
      if (diffIdx.value >= 0) {
        idx = (diffIdx.value + delta + els.length) % els.length;
      } else if (delta > 0) {
        idx = els.findIndex(e => e.offsetTop > pane.scrollTop + 8);
        if (idx < 0) idx = 0;
      } else {
        idx = -1;
        for (let i = els.length - 1; i >= 0; i--) {
          if (els[i].offsetTop < pane.scrollTop - 8) { idx = i; break; }
        }
        if (idx < 0) idx = els.length - 1;
      }
      diffIdx.value = idx;
      jumpTo(els[idx]);
    }
    const nextDiff = () => stepDiff(1);
    const prevDiff = () => stepDiff(-1);
    // 字符级差异（与结果页同一算法 computeOpcodes + segments）：按配对号取 diff 记录对 A/B 文本实时计算，
    // 差异字符用 seg-del / seg-ins / seg-rep 高亮（equal/单侧记录无配对号，走整行底色）
    const charSegs = computed(() => {
      const m = new Map();
      if (!data.value) return m;
      const aT = new Map(), bT = new Map();
      for (const sg of segs.value) {
        for (const r of (sg.a && sg.a.records) || []) if (r.pair != null) aT.set(r.pair, r.text);
        for (const r of (sg.b && sg.b.records) || []) if (r.pair != null) bT.set(r.pair, r.text);
      }
      for (const [p, a] of aT) {
        const b = bT.get(p);
        if (b == null) continue;
        const ops = computeOpcodes(a, b);
        m.set(p, { a: segments(a, ops, "a"), b: segments(b, ops, "b") });
      }
      return m;
    });
    function recSegs(r, side) {
      if (!r || r.pair == null) return null;
      const p = charSegs.value.get(r.pair);
      return p ? p[side] : null;
    }
    // 段标题：模板版式签名本身即「段 N」，不再重复段序号
    const segTitle = (sg) => (sg.sig && sg.sig.startsWith("段 ")) ? sg.sig : "段 " + sg.index + " · " + sg.sig;
    return { data, loading, err, segs, paneA, paneB, onScroll, segHeight, lineCount, totalRecords, markStats, diffTotal, nextDiff, prevDiff, segTitle, recSegs };
  },
  template: `
  <div class="rs-mask" @click.self="$emit('close')">
    <div class="rs-panel">
      <div class="rs-head">
        <span class="rs-title">⤢ 还原报表</span>
        <span class="rs-meta" v-if="data">段数 {{ segs.length }} · 折行 {{ data.fold_lines }} 行（每条记录还原为一行）· 记录 {{ totalRecords('a') }} / {{ totalRecords('b') }} · 两侧滚动联动</span>
        <span class="rs-legend" v-if="data">
          <span class="lg diff" title="与对比结果一致：部分匹配（内容有差异）的记录">部分匹配 {{ markStats.a.diff }} / {{ markStats.b.diff }}</span>
          <span class="lg only" title="仅一侧存在的记录（单侧不匹配）">单侧 {{ markStats.a.only + markStats.b.only }}</span>
        </span>
        <button class="mini-btn" v-if="data" @click="prevDiff" :disabled="!diffTotal"
                title="在 A 侧面板内跳到上一条差异记录，B 侧随联动同步">上一处差异 ⇡</button>
        <button class="mini-btn" v-if="data" @click="nextDiff" :disabled="!diffTotal"
                title="在 A 侧面板内跳到下一条差异记录，B 侧随联动同步">下一处差异 ⇣</button>
        <button class="modal-x" @click="$emit('close')" title="关闭（Esc）">✕</button>
      </div>
      <div class="rs-body" v-if="loading">还原中…</div>
      <div class="rs-body" v-else-if="err"><div class="error-box" style="margin:14px;">{{ err }}</div></div>
      <div class="rs-cols" v-else>
        <div class="rs-pane" ref="paneA" @scroll="onScroll(paneA, paneB)">
          <div class="rs-content">
            <div class="rs-colhead">{{ sourceA || 'A' }}</div>
            <div class="rs-seg" v-for="sg in segs" :key="'a' + sg.index" :style="{ minHeight: segHeight(sg) + 'px' }">
              <div class="rs-segtitle">{{ segTitle(sg) }}（{{ lineCount(sg.a) }} 行）</div>
              <template v-if="sg.a.present">
                <div class="rs-line head" v-for="(l, i) in sg.a.header" :key="'h' + i">{{ l }}</div>
                <div class="rs-line rec" :class="r.mark" v-for="(r, i) in sg.a.records" :key="'r' + i"><template v-if="recSegs(r, 'a')"><span v-for="(cs, ci) in recSegs(r, 'a')" :key="ci" :class="cs.cls">{{ cs.text }}</span></template><template v-else>{{ r.text }}</template></div>
                <div class="rs-line foot" v-for="(l, i) in sg.a.footer" :key="'f' + i">{{ l }}</div>
              </template>
              <div class="rs-absent" v-else>（{{ sourceA || 'A' }} 侧无此段）</div>
            </div>
          </div>
        </div>
        <div class="rs-pane" ref="paneB" @scroll="onScroll(paneB, paneA)">
          <div class="rs-content">
            <div class="rs-colhead">{{ sourceB || 'B' }}</div>
            <div class="rs-seg" v-for="sg in segs" :key="'b' + sg.index" :style="{ minHeight: segHeight(sg) + 'px' }">
              <div class="rs-segtitle">{{ segTitle(sg) }}（{{ lineCount(sg.b) }} 行）</div>
              <template v-if="sg.b.present">
                <div class="rs-line head" v-for="(l, i) in sg.b.header" :key="'h' + i">{{ l }}</div>
                <div class="rs-line rec" :class="r.mark" v-for="(r, i) in sg.b.records" :key="'r' + i"><template v-if="recSegs(r, 'b')"><span v-for="(cs, ci) in recSegs(r, 'b')" :key="ci" :class="cs.cls">{{ cs.text }}</span></template><template v-else>{{ r.text }}</template></div>
                <div class="rs-line foot" v-for="(l, i) in sg.b.footer" :key="'f' + i">{{ l }}</div>
              </template>
              <div class="rs-absent" v-else>（{{ sourceB || 'B' }} 侧无此段）</div>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>`,
};

/* 报表结果页：摘要卡（条数/表头表尾/匹配统计/条数核对）+ 三分区（表头 / 业务内容 / 表尾）。 */
const ReportResultView = {
  components: { ReportZone, ReportRestoreOverlay },
  emits: ["back"],
  props: ["jobId"],
  setup(props, { emit }) {
    const { scrollSyncOn, toggle: toggleScrollSync } = useScrollSyncToggle(); // A/B 滚动联动开关
    const sum = ref(null); let timer = null;
    const restoreOpen = ref(false); // 悬浮「还原报表」视图
    async function load() {
      try {
        sum.value = await api(`/api/report-jobs/${props.jobId}/summary`);
        const st = sum.value.status;
        if (st === "pending" || st === "running") timer = setTimeout(load, 2000);
      } catch (e) {}
    }
    onMounted(load);
    const s = computed(() => (sum.value && sum.value.summary) || null);
    const cfg = computed(() => (sum.value && sum.value.config) || {});
    const confHit = computed(() => !!cfg.value.conf_hit);
    const confHint = computed(() => {
      const c = cfg.value;
      if (!confHit.value) return "配置来源：conf 规则未命中（昵称「" + (c.nickname || "—") + "」无对应规则）→ 默认整行对比";
      let t = "配置来源：conf 规则（已命中昵称「" + c.nickname + "」";
      const cur = [];
      if (c.conf_key_seq) cur.push("KEYSEQ=" + c.conf_key_seq);
      if (c.conf_omit_seq) cur.push("OMITSEQ=" + c.conf_omit_seq);
      t += cur.length ? "，conf 当前 " + cur.join(" / ") : "，conf 未配置主键 = 整行对比";
      return t + "）";
    });
    // 重跑（就地覆盖原结果）：sync=true 按昵称重查 conf 规则刷新主键/跳过栏位
    const busyRerun = ref(false); const rerunErr = ref("");
    async function doRerun(sync) {
      const msg = sync
        ? "将按昵称重新读取 conf 规则（主键/跳过栏位）并就地重跑，覆盖原结果。确认？"
        : "将沿用本次配置就地重跑，覆盖原结果。确认？";
      if (!(await askConfirm(msg, { okText: "重新执行" }))) return;
      busyRerun.value = true; rerunErr.value = "";
      try {
        await jpost(`/api/report-jobs/${props.jobId}/rerun`, { sync });
        await load(); // 状态转 pending 后 load 内部持续轮询，完成后视图自动刷新
      } catch (e) { rerunErr.value = e.message; }
      finally { busyRerun.value = false; }
    }
    const fileName = (p) => (p || "").split(/[\\/]/).pop();
    // A/B 分区命名：读本次配置的 SRCA/SRCB（提交表单输入），缺省回退 A/B（需求 3.1：结果页需用用户命名）
    const sourceA = computed(() => srcA(cfg.value));
    const sourceB = computed(() => srcB(cfg.value));
    // 关注栏位类型映射（col_seq → 行）：差异栏位 [X-YYYY] 前缀用
    const monitorMap = ref({});
    async function loadMonitor() {
      try {
        const d = await api(`/api/jobs/${props.jobId}/discard-cols`);
        const m = {};
        for (const row of (d.rows || [])) m[row.col_seq] = row;
        monitorMap.value = m;
      } catch (e) { /* 未命中/未完成：前缀静默缺失 */ }
    }
    onMounted(loadMonitor);
    watch(() => props.jobId, () => { monitorMap.value = {}; loadMonitor(); });
    /* 条数核对展示：相符项收敛为汇总一行，仅逐条列出不符项（避免多段报表平铺几十行）。 */
    const countCheckText = computed(() => {
      if (!s.value || !s.value.count_checks || !s.value.count_checks.length) return [];
      const fmt = (c) =>
        `${c.side}侧 段${c.section + 1}：声明 ${c.declared == null ? '—' : c.declared} / 实计 ${c.counted}`;
      const bad = s.value.count_checks.filter(c => !c.match);
      const okCount = s.value.count_checks.length - bad.length;
      const lines = [];
      if (okCount) lines.push(`✓ ${okCount} 段声明条数与实计相符`);
      bad.forEach(c => lines.push(fmt(c) + ' ✗ 不符'));
      return lines;
    });
    const exportHref = computed(() => `/api/report-jobs/${props.jobId}/export`);
    return { sum, s, cfg, confHit, confHint, busyRerun, rerunErr, doRerun, fileName, countCheckText, exportHref, REPORT_STATUS, sourceA, sourceB, monitorMap, scrollSyncOn, toggleScrollSync, restoreOpen, goBack: () => emit("back") };
  },
  template: `
  <div v-if="sum">
    <PageHeader back-text="返回批次" @back="goBack" :title="sum.label || '报表对比结果'">
      <template #meta>
        <span class="jid">{{ fileName(sum.file_a) }} ↔ {{ fileName(sum.file_b) }}</span>
        <span class="badge-status" :class="sum.status">{{ REPORT_STATUS[sum.status] || sum.status }}</span>
      </template>
      <template #actions>
        <button class="mini-btn sync-toggle" :class="{ off: !scrollSyncOn }" @click="toggleScrollSync"
                :title="scrollSyncOn ? '明细展开后 A/B 两侧横向滚动联动中；点击改为两侧独立滚动' : '当前两侧独立滚动；点击恢复联动'">
          {{ scrollSyncOn ? '🔗 两侧联动：开' : '🔗 两侧联动：关' }}</button>
        <a class="mini-btn" :href="exportHref"
           title="仅导出单侧不匹配 + 行部分匹配（部分匹配一条差异栏位一行）">⬇ 导出差异 CSV</a>
      </template>
    </PageHeader>
    <!-- 配置卡片（始终显示；error 态重跑即重试入口） -->
    <div class="card">
      <div class="card-head">⚙️ 本次对比配置
        <div class="head-actions">
          <button class="mini-btn" @click="doRerun(true)" :disabled="busyRerun"
                  title="按昵称重新读取 conf 规则（主键/跳过栏位）后就地重跑">↻ 同步最新配置并重跑</button>
          <button class="mini-btn" @click="doRerun(false)" :disabled="busyRerun"
                  title="沿用本次配置就地重跑">↺ 重新执行</button>
        </div>
      </div>
      <div class="card-body">
        <div class="cfg-files">{{ sourceA }}: <code>{{ sum.file_a }}</code> &nbsp;↔&nbsp; {{ sourceB }}: <code>{{ sum.file_b }}</code></div>
        <div class="form-grid" style="margin-top:12px;">
          <div class="field"><label>昵称</label><input :value="cfg.nickname" readonly /></div>
          <div class="field mono"><label>文件名</label><input :value="cfg.file_name" readonly /></div>
          <div class="field mono"><label>主键序列 KEYSEQ</label><input :value="cfg.key_seq" readonly placeholder="（空 = 整行对比）" /></div>
          <div class="field mono"><label>跳过序列 OMITSEQ</label><input :value="cfg.omit_seq" readonly placeholder="（空 = 不跳过）" /></div>
          <div class="field"><label>{{ sourceA }} 来源名称（A 分区显示名）</label><input :value="cfg.source_a || 'A'" readonly /></div>
          <div class="field"><label>{{ sourceB }} 来源名称（B 分区显示名）</label><input :value="cfg.source_b || 'B'" readonly /></div>
        </div>
        <div style="margin-top:10px;font-size:12px;color:var(--text-soft);">{{ confHint }}</div>
        <div class="error-box" v-if="rerunErr" style="margin-top:10px;">{{ rerunErr }}</div>
      </div>
    </div>
    <!-- 关注字段监测（昵称命中才有内容） -->
    <DiscardCard :job-id="jobId" />
    <div class="card" v-if="sum.status === 'error'">
      <div class="card-head">❌ 对比失败</div>
      <div class="card-body"><div class="error-box">{{ sum.error }}</div></div>
    </div>
    <!-- 重跑进行中：结果文件正被覆盖，避免展示半截结果 -->
    <template v-else-if="sum.status === 'pending' || sum.status === 'running'">
      <div class="card"><div class="card-body loading">⏳ 对比执行中，结果就绪后自动刷新…</div></div>
    </template>
    <template v-else>
      <div class="card">
        <div class="card-head">🧾 对比概览</div>
        <div class="card-body" v-if="s">
          <div class="summary-metrics">
            <div class="metric total"><div class="num">{{ s.row_count_a }}</div><div class="lbl">总条数 {{ sourceA }}（程序计数）</div></div>
            <div class="metric total"><div class="num">{{ s.row_count_b }}</div><div class="lbl">总条数 {{ sourceB }}（程序计数）</div></div>
            <div class="metric diff"><div class="num">{{ s.header_line_diff }}</div><div class="lbl">表头差异行</div></div>
            <div class="metric diff"><div class="num">{{ s.footer_line_diff }}</div><div class="lbl">表尾差异行</div></div>
            <div class="metric"><div class="num">{{ s.equal }}</div><div class="lbl">完全匹配</div></div>
            <div class="metric diff"><div class="num">{{ s.partial }}</div><div class="lbl">部分匹配</div></div>
            <div class="metric only"><div class="num">{{ s.only_a }}</div><div class="lbl">仅{{ sourceA }}有</div></div>
            <div class="metric only"><div class="num">{{ s.only_b }}</div><div class="lbl">仅{{ sourceB }}有</div></div>
          </div>
          <div style="margin-top:10px;font-size:12px;color:var(--text-soft);">
            报表段数 {{ sourceA }}/{{ sourceB }}：{{ s.section_count_a }} / {{ s.section_count_b }}
            <span v-if="s.control_format" class="group-badge" style="margin-left:8px;" title="控制行版式（1@OD@|）：无需模板，自分区解析；业务记录按折行原貌逐行对照">📐 控制行版式 · 折行 {{ s.fold_lines }} 行</span>
            <span v-if="s.field_names && s.field_names.length" style="margin-left:12px;">加工字段（铺底）：{{ s.field_names.join('、') }}</span>
          </div>
          <div v-if="countCheckText.length" style="margin-top:10px;font-size:12px;">
            <div style="font-weight:600;margin-bottom:4px;">条数核对（表尾声明 vs 程序计数）</div>
            <div v-for="(t,i) in countCheckText" :key="i"
                 :style="t.includes('✗') ? 'color:var(--diff-bar)' : 'color:var(--text-soft)'">{{ t }}</div>
          </div>
          <div v-if="s.warnings && s.warnings.length" class="no-rule" style="margin-top:10px;">
            ⚠ 解析提示：{{ [...new Set(s.warnings)].join('；') }}
          </div>
        </div>
      </div>

      <!-- key 含 finished_at：就地重跑完成后强制分区重挂载重新取数 -->
      <ReportZone :job-id="jobId" section="header" zone="all" title="报表头 · 全部行对照（差异字符高亮）" tone="diff"
                  :default-open="true" :source-a="sourceA" :source-b="sourceB" :field-names="s.field_names || []" :monitor-map="monitorMap" :cond-tips="condTips" :key="'h' + jobId + '-' + (sum.finished_at || 0)" />
      <ReportZone :job-id="jobId" section="footer" zone="all" title="报表尾 · 全部行对照（差异字符高亮）" tone="diff"
                  :default-open="true" :source-a="sourceA" :source-b="sourceB" :field-names="s.field_names || []" :monitor-map="monitorMap" :cond-tips="condTips" :key="'f' + jobId + '-' + (sum.finished_at || 0)" />
      <ReportZone :job-id="jobId" section="data" zone="diff" title="业务内容 · 部分匹配" tone="diff"
                  :default-open="true" :source-a="sourceA" :source-b="sourceB" :field-names="s.field_names || []" :monitor-map="monitorMap" :cond-tips="condTips" :key="'d1' + jobId + '-' + (sum.finished_at || 0)" />
      <ReportZone :job-id="jobId" section="data" zone="unmatched" title="业务内容 · 单侧不匹配" tone="unmatched"
                  :default-open="true" :source-a="sourceA" :source-b="sourceB" :monitor-map="monitorMap" :cond-tips="condTips" :key="'d2' + jobId + '-' + (sum.finished_at || 0)" />
      <ReportZone :job-id="jobId" section="data" zone="equal" title="业务内容 · 完全匹配（已按字段排序对齐）" tone="equal"
                  :default-open="false" :source-a="sourceA" :source-b="sourceB" :monitor-map="monitorMap" :cond-tips="condTips" :key="'d3' + jobId + '-' + (sum.finished_at || 0)" />
    </template>
    <!-- 悬浮还原按钮：按段还原完整报表（报表头 + 段内全部记录[消除折行] + 报表尾），新旧两侧分列联动 -->
    <button class="fab" v-if="sum.status === 'done'" @click="restoreOpen = true"
            title="按段还原完整报表：报表头 + 段内全部记录（消除折行，一条一行）+ 报表尾；新旧两侧分列、滚动联动">⤢ 还原报表</button>
    <ReportRestoreOverlay v-if="restoreOpen" :job-id="jobId" :source-a="sourceA" :source-b="sourceB" @close="restoreOpen = false" />
  </div>
  <div v-else class="loading">加载中…</div>`,
};

/* ---------- 【自定义格式对比】：非传统结构化文本（一段段报文，如 MT950）按用户指定的段起止/主键正则对比 ---------- */

/* 自定义格式对比首页：路径 / 上传双模式 + 段格式配置（起始/结束/主键正则）+ 批次列表。 */
const CustomPage = {
  emits: ["open-batch"],
  setup(props, { emit }) {
    const mode = ref("path");
    const form = reactive({ start_pattern: "^\\{1:", end_pattern: "^-\\}", key_pattern: ":20:(\\S+)", scene_sort: "", dir_a: "", dir_b: "", label: "", source_a: "", source_b: "",
      conf_name: "", join_enabled: false, join_key_pattern: "", join_scene61_key_pattern: "",
      join_file_pattern: "", join_fetch_seq: "", join_target_key_seq: "", join_dir_a: "", join_dir_b: "",
      join_label: "", join_delimiter: "", join_encoding: "", join_trailer_prefix: "" });
    const up = reactive({ files_a: [], files_b: [] });
    const busy = ref(false); const err = ref("");
    function onFiles(ev, target) { up[target] = Array.from(ev.target.files); }
    function useMt950() {
      form.start_pattern = "^\\{1:"; form.end_pattern = "^-\\}"; form.key_pattern = ":20:(\\S+)";
    }
    // ---- 自定义格式对比命名配置：载入 / 另存（/api/custom-configs）----
    const JOIN_KEYS = CUSTOM_JOIN_FIELDS;
    const cfList = ref([]); const cfPick = ref("");
    async function loadCfList() {
      try { cfList.value = (await api("/api/custom-configs")).configs || []; }
      catch (e) { cfList.value = []; }
    }
    onMounted(loadCfList);
    async function applyCf() {
      if (!cfPick.value) { notify("请先选择要载入的自定义格式配置", "error"); return; }
      try {
        const c = (await api("/api/custom-configs/get?nickname=" + encodeURIComponent(cfPick.value))).config;
        form.start_pattern = c.start_pattern || "";
        form.end_pattern = c.end_pattern || "";
        form.key_pattern = c.key_pattern || "";
        form.scene_sort = c.scene_sort || "";
        form.source_a = c.source_a || "";
        form.source_b = c.source_b || "";
        if (c.label) form.label = c.label;
        form.conf_name = c.nickname || "";
        form.join_enabled = !!c.join_enabled;
        fillJoinForm(form, JOIN_KEYS, c, !!c.join_enabled);
        notify("已载入配置「" + c.nickname + "」");
      } catch (e) { notify(e.message, "error"); }
    }
    async function saveCf() {
      const nick = await askInput({ title: "保存自定义格式对比配置",
        message: "为当前段起止 / 主键 / 场次排序 / 关联补充命名配置",
        value: form.conf_name || cfPick.value || "", placeholder: "配置名称" });
      if (nick === null) return;
      if (!nick.trim()) { notify("配置名称不能为空", "error"); return; }
      try {
        const body = { nickname: nick.trim(), start_pattern: form.start_pattern,
          end_pattern: form.end_pattern, key_pattern: form.key_pattern, scene_sort: form.scene_sort,
          source_a: form.source_a, source_b: form.source_b, label: form.label };
        Object.assign(body, joinBodyFields(form, JOIN_KEYS));
        await jpost("/api/custom-configs", body);
        form.conf_name = nick.trim(); cfPick.value = nick.trim();
        await loadCfList();
        notify("配置已保存：" + nick.trim());
      } catch (e) { notify(e.message, "error"); }
    }
    function joinPayload() {
      return {
        ...joinBodyFields(form, CUSTOM_JOIN_FIELDS),
        conf_name: form.conf_name || null,
      };
    }
    async function submitPath() {
      err.value = "";
      if (!form.dir_a || !form.dir_b) { err.value = "请填写文本路径 A / B"; return; }
      if (!form.start_pattern) { err.value = "请填写段起始匹配式"; return; }
      busy.value = true;
      try {
        const r = await jpost("/api/custom-compare", {
          start_pattern: form.start_pattern, end_pattern: form.end_pattern || null,
          key_pattern: form.key_pattern || null, scene_sort: form.scene_sort || null,
          dir_a: form.dir_a, dir_b: form.dir_b, label: form.label || null,
          source_a: form.source_a || null, source_b: form.source_b || null,
          ...joinPayload(),
        });
        emit("open-batch", r.batch_id);
      } catch (e) { err.value = e.message; } finally { busy.value = false; }
    }
    async function submitUpload() {
      err.value = "";
      if (!up.files_a.length || !up.files_b.length) { err.value = "请选择 A / B 两侧文本文件"; return; }
      if (!form.start_pattern) { err.value = "请填写段起始匹配式"; return; }
      busy.value = true;
      try {
        const fd = new FormData();
        up.files_a.forEach(f => fd.append("files_a", f));
        up.files_b.forEach(f => fd.append("files_b", f));
        const r = await api("/api/custom-compare/upload", { method: "POST", body: fd });
        const r2 = await jpost("/api/custom-compare", {
          start_pattern: form.start_pattern, end_pattern: form.end_pattern || null,
          key_pattern: form.key_pattern || null, scene_sort: form.scene_sort || null,
          dir_a: r.dir_a, dir_b: r.dir_b, label: form.label || null,
          source_a: form.source_a || null, source_b: form.source_b || null,
          ...joinPayload(),
        });
        emit("open-batch", r2.batch_id);
      } catch (e) { err.value = e.message; } finally { busy.value = false; }
    }
    return { mode, form, up, busy, err, submitPath, submitUpload, onFiles, useMt950, REPORT_STATUS, fmtTime,
             cfList, cfPick, applyCf, saveCf };
  },
  template: `
  <div>
    <PageHeader title="自定义格式对比" sub="非传统结构化文本（如 MT950 报文）按段起止/主键正则解析并配对对比" />
    <div class="card">
      <div class="card-head">📐 新建自定义格式对比（非传统结构化文本 · 按段解析匹配）</div>
      <div class="card-body">
        <div class="star-filter" style="margin-bottom:12px;">
          <button :class="{active: mode==='path'}" @click="mode='path'">📁 设置比对路径</button>
          <button :class="{active: mode==='upload'}" @click="mode='upload'">⬆ 上传文件对比</button>
        </div>
        <div style="display:flex;align-items:center;gap:8px;margin-bottom:12px;flex-wrap:wrap;">
          <span class="count">自定义格式配置：</span>
          <select v-model="cfPick" style="min-width:220px;">
            <option value="">（手填，不引用配置）</option>
            <option v-for="c in cfList" :key="c.nickname" :value="c.nickname">{{ c.nickname }}</option>
          </select>
          <button class="mini-btn" @click="applyCf" :disabled="!cfPick" title="用所选命名配置覆盖下方全部字段（含关联补充）">📥 载入</button>
          <button class="mini-btn" @click="saveCf" title="把当前表单（含关联补充）另存为命名配置，可在配置管理页维护">💾 保存为配置</button>
        </div>
        <div class="form-grid single">
          <label class="field">段起始匹配式（正则，必填；命中行 = 一段的开始）
            <div style="display:flex;gap:8px;">
              <input v-model="form.start_pattern" placeholder="如 ^\\{1:（MT950 报文段起始）" spellcheck="false" style="flex:1;" />
              <button class="mini-btn" style="align-self:center;" @click="useMt950" title="填入 MT950 报文示例">MT950 示例</button>
            </div>
          </label>
          <label class="field">段结束匹配式（正则，可选；命中行 = 一段的结束。留空 = 段延伸到下一段起始行之前）
            <input v-model="form.end_pattern" placeholder="如 ^-\\}（MT950 报文段结束）" spellcheck="false" />
          </label>
          <label class="field">主键提取式（正则，可选；取段内首个命中行的捕获组 1 作主键配对，免疫段序差异。留空 = 按段全文精确匹配）
            <input v-model="form.key_pattern" placeholder="如 :20:(\\S+)（MT950 报文 :20: 域作主键）" spellcheck="false" />
          </label>
          <label class="field">场次排序（可选；段内同场次标签如 :61: 的块之间按排序键重排后再对比；同时是跨段 :61 流水核对提取流水号的键）
            <input v-model="form.scene_sort" placeholder="① 1,21~36（第1行第21~36字符）② /[0-9]{9}/（首个正则命中）；多组用 ; 分隔" spellcheck="false" />
          </label>
          <label class="field">文本路径 A（旧）
            <input v-if="mode==='path'" v-model="form.dir_a" placeholder="如 O:\\CodeRepos\\NonStructuralData" spellcheck="false" />
            <input v-else type="file" multiple @change="onFiles($event,'files_a')" />
          </label>
          <label class="field">文本路径 B（新）
            <input v-if="mode==='path'" v-model="form.dir_b" placeholder="目录按文件名配对；也可直接填单文件路径" spellcheck="false" />
            <input v-else type="file" multiple @change="onFiles($event,'files_b')" />
          </label>
          <label class="field">批次标签（可选，显示在批次任务中）
            <input v-model="form.label" placeholder="如 MT950 对账核对" />
          </label>
          <label class="field">A 来源名称（可选，替代“A”显示于总结报告）
            <input v-model="form.source_a" placeholder="默认 A，如 旧线/IBM" />
          </label>
          <label class="field">B 来源名称（可选，替代“B”显示于总结报告）
            <input v-model="form.source_b" placeholder="默认 B，如 新线/X86" />
          </label>
          <label class="field">配置名称（可选，记录到作业配置，供配置管理页识别）
            <input v-model="form.conf_name" placeholder="如 MT950 对账标准配置" />
          </label>
        </div>
        <div class="join-form-box">
          <div class="jfb-head">🔗 文本连接对比 · 双向外联补充（可选，支持保存为命名配置复用）
            <label style="display:inline-flex;align-items:center;gap:6px;margin-left:10px;font-weight:400;">
              <input type="checkbox" v-model="form.join_enabled" />启用关联
            </label>
            <span class="hint">A、B 按各自目录与命名规则分别链接外联文本；补充内容追加在原文之后展示/导出，外联差异只高亮不改段状态与统计</span>
          </div>
          <div class="form-grid single" v-if="form.join_enabled">
            <label class="field">关联键提取式（正则；对段内行查找首个命中取捕获组 1。留空 = 用段主键）
              <input v-model="form.join_key_pattern" placeholder="如 :20:(\\S+)；可空用段主键" spellcheck="false" />
            </label>
            <label class="field">:61 场次关联键提取式（可选；跨段 :61 流水结果按此键提取，留空回退场次排序键）
              <input v-model="form.join_scene61_key_pattern" placeholder="可空回退场排序键" spellcheck="false" />
            </label>
            <label class="field">命名规则模板（必填；支持 {key} 占位、* ? 通配、真 gzip 魔数解压；也可写带子目录的路径）
              <input v-model="form.join_file_pattern" placeholder="如 REF_{key}.txt 或 ext_*.txt" spellcheck="false" />
            </label>
            <label class="field">取数列（外联文本 1-based 列号，多列用 / 分隔；必填）
              <input v-model="form.join_fetch_seq" placeholder="如 2/3" />
            </label>
            <label class="field">外联内键栏位（外联文本 1-based 列号，按该列值 = 关联键过滤后取首条；留空 = 不按内键过滤直接取首条）
              <input v-model="form.join_target_key_seq" placeholder="如 1（可空）" />
            </label>
            <label class="field">外联目录 A（留空 = A 源文本所在目录）
              <input v-model="form.join_dir_a" placeholder="如 O:/Data/extA（可空）" spellcheck="false" />
            </label>
            <label class="field">外联目录 B（留空 = B 源文本所在目录）
              <input v-model="form.join_dir_b" placeholder="如 O:/Data/extB（可空）" spellcheck="false" />
            </label>
            <label class="field">补充区标签（可选；显示在结果汇总与导出列名前缀）
              <input v-model="form.join_label" placeholder="如 客户信息" />
            </label>
            <label class="field">外联分隔符（可选；留空默认「 | 」）
              <input v-model="form.join_delimiter" placeholder="留空默认  |  " spellcheck="false" />
            </label>
            <label class="field">外联编码（可选；留空 = auto）
              <input v-model="form.join_encoding" placeholder="auto / gb18030 / utf-8" spellcheck="false" />
            </label>
            <label class="field">外联尾部前缀（可选；留空默认 |||||）
              <input v-model="form.join_trailer_prefix" placeholder="留空默认 |||||" spellcheck="false" />
            </label>
          </div>
        </div>
        <div class="btn-row" style="margin-top:10px;">
          <button v-if="mode==='path'" class="btn primary" :disabled="busy" @click="submitPath">{{ busy ? '提交中…' : '开始段对比' }}</button>
          <button v-else class="btn primary" :disabled="busy" @click="submitUpload">{{ busy ? '上传并对比中…' : '上传并开始段对比' }}</button>
          <span class="count" style="align-self:center;">段 = 起始行（含）~ 结束行（含）；行展示保持段内原始行原貌</span>
        </div>
        <div class="error-box" v-if="err">{{ err }}</div>
      </div>
    </div>
  </div>`,
};

/* 自定义格式对比批次详情：总览 + 子作业（段数/匹配统计）。 */
const CustomBatchView = {
  emits: ["open", "back", "summary"],
  props: ["batchId"],
  setup(props, { emit }) {
    const ov = ref(null); const q = ref(""); let timer = null; let stopped = false;
    async function load() {
      if (stopped) return;
      try {
        ov.value = await api("/api/batches/" + props.batchId);
        const running = (ov.value.children || []).some(c => c.status === "pending" || c.status === "running");
        if (running) timer = setTimeout(load, 2000);
      } catch (e) {}
    }
    onMounted(load);
    const children = computed(() => {
      const ql = q.value.trim().toLowerCase();
      let list = (ov.value && ov.value.children) || [];
      return !ql ? list : list.filter(c =>
        ((c.label || "") + baseName2(c.file_a)).toLowerCase().includes(ql));
    });
    async function editLabel() {
      const cur = (ov.value && ov.value.batch && ov.value.batch.label) || "";
      const v = await askInput({ title: "设置批次标签", message: "留空即清除标签", value: cur, placeholder: "标签内容" });
      if (v === null) return;
      try { await jpost("/api/batches/" + props.batchId + "/label", { label: v });
            if (ov.value && ov.value.batch) ov.value.batch.label = v; }
      catch (e) { notify(e.message, "error"); }
    }
    function baseName2(p) { return (p || "").split(/[\\/]/).pop(); }
    // 子文件分页 lazy load（默认 100/页）
    const pgChildren = usePager(() => children.value, 100);
    watch(q, () => pgChildren.reset());
    // 需求①别名：批次级来源名（子作业首个非默认 source_a/source_b 生效，缺省 A/B）
    const srcA = computed(() => {
      for (const c of (ov.value && ov.value.children) || []) {
        const s = (c.config || {}).source_a;
        if (s && s !== "A") return s;
      }
      return "A";
    });
    const srcB = computed(() => {
      for (const c of (ov.value && ov.value.children) || []) {
        const s = (c.config || {}).source_b;
        if (s && s !== "B") return s;
      }
      return "B";
    });
    return { ov, q, children, pgChildren, fmtTime, baseName: baseName2, editLabel, REPORT_STATUS, srcA, srcB,
             open: (id) => emit("open", id), goBack: () => emit("back") };
  },
  template: `
  <div v-if="ov">
    <PageHeader back-text="返回段对比" @back="goBack" title="自定义格式对比批次">
      <template #meta>
        <span class="jid">{{ ov.batch.batch_id }}</span>
        <span class="group-badge" v-if="ov.batch.label">🏷 {{ ov.batch.label }}</span>
        <button class="mini-btn" @click="editLabel">{{ ov.batch.label ? '改标签' : '加标签' }}</button>
        <span class="badge-status" :class="ov.status">{{ REPORT_STATUS[ov.status] || ov.status }}</span>
      </template>
      <template #actions>
        <button class="mini-btn" @click="$emit('summary')"
                title="打开批次情况总结（概览 / 偏离度 Top / 关注字段监测，可下载 HTML）">📋 批次情况总结</button>
      </template>
    </PageHeader>
    <div class="card">
      <div class="card-head">📐 批次概况</div>
      <div class="card-body">
        <div class="summary-metrics">
          <div class="metric total"><div class="num">{{ ov.total_files }}</div><div class="lbl">文件数</div></div>
          <div class="metric diff"><div class="num">{{ ov.diff_files }}</div><div class="lbl">存在差异</div></div>
          <div class="metric"><div class="num">{{ ov.done }}</div><div class="lbl">已完成</div></div>
        </div>
        <div style="margin-top:12px;font-size:12px;color:var(--text-soft);">
          {{ srcA }}：{{ ov.batch.dir_a }}<br/>{{ srcB }}：{{ ov.batch.dir_b }}<br/>{{ ov.batch.config_source }}
        </div>
        <div v-if="ov.batch.no_rule_files && ov.batch.no_rule_files.length" class="no-rule" style="margin-top:10px;">
          ⚠ 未配对（{{ srcB }} 侧无同名文件）：<FoldHint :text="ov.batch.no_rule_files.join('、')" />
        </div>
      </div>
    </div>
    <!-- 关注字段监测（昵称命中才有内容；批次运行中显示等待） -->
    <DiscardCard :batch-id="ov.batch.batch_id" />
    <div class="card">
      <div class="card-head">📄 段对比结果（点击查看单文件详情）
        <div class="head-actions">
          <ListPager :page="pgChildren.page" :pages="pgChildren.pages" :total="pgChildren.total" :size="pgChildren.size"
                     @go="pgChildren.go" @resize="pgChildren.resize" />
        </div>
      </div>
      <div class="card-body" style="padding:12px 18px;">
        <div class="field"><input v-model="q" placeholder="🔎 按文件名模糊搜索" /></div>
      </div>
      <div>
        <div class="empty" v-if="!children.length">无匹配文件</div>
        <div class="job-row" v-for="c in pgChildren.paged" :key="c.job_id" @click="open(c.job_id)">
          <span class="jid">{{ baseName(c.file_a) }}</span>
          <span class="badge-status" :class="c.status">{{ REPORT_STATUS[c.status] || c.status }}</span>
          <span v-if="c.error" class="count" style="color:var(--diff-bar);" :title="c.error">✗ {{ c.error }}</span>
          <span class="count" v-else-if="c.summary">
            段数 {{ c.summary.equal + c.summary.diff + c.summary.only_a }}↔{{ c.summary.equal + c.summary.diff + c.summary.only_b }} ·
            一致 {{ c.summary.equal }} · 有差异 <b style="color:var(--diff-bar)">{{ c.summary.diff }}</b> ·
            仅{{ srcA }} {{ c.summary.only_a }} / 仅{{ srcB }} {{ c.summary.only_b }}
          </span>
        </div>
      </div>
    </div>
  </div>
  <div v-else class="loading">加载中…</div>`,
};

/* 自定义格式对比结果页：摘要卡（段数/匹配统计/主键未命中/残行）+ 段差异分区。 */
const CustomResultView = {
  components: { ReportZone },
  emits: ["back"],
  props: ["jobId"],
  setup(props, { emit }) {
    const { scrollSyncOn, toggle: toggleScrollSync } = useScrollSyncToggle(); // A/B 滚动联动开关
    const sum = ref(null); let timer = null;
    async function load() {
      try {
        sum.value = await api(`/api/custom-jobs/${props.jobId}/summary`);
        const st = sum.value.status;
        if (st === "pending" || st === "running") timer = setTimeout(load, 2000);
        else if (s.value) fillCfg();
      } catch (e) {}
    }
    onMounted(load);
    const s = computed(() => (sum.value && sum.value.summary) || null);
    const fileName = (p) => (p || "").split(/[\\/]/).pop();
    const exportHref = computed(() => `/api/custom-jobs/${props.jobId}/export`);
    // 需求①别名：两侧来源名（summary 端点从 JSON configLine 的 srca/srcb 解析，缺省 A/B）
    const sourceA = computed(() => (sum.value && sum.value.source_a) || "A");
    const sourceB = computed(() => (sum.value && sum.value.source_b) || "B");

    // ---- 配置修改 + 重跑同昵称（需求⑤：单文本界面改配置后重跑本批次同昵称文本） ----
    const zoneNonce = ref(0);
    const cfg = reactive({ start: "", end: "", key: "", scene_sort: "", conf_name: "", join_enabled: false,
      join_key_pattern: "", join_scene61_key_pattern: "", join_file_pattern: "", join_fetch_seq: "",
      join_target_key_seq: "", join_dir_a: "", join_dir_b: "", join_label: "", join_delimiter: "",
      join_encoding: "", join_trailer_prefix: "" });
    const cfgEditing = ref(false); const cfgBusy = ref(false); const cfgErr = ref("");
    const joinMeta = computed(() => (sum.value && sum.value.join_meta) || null);
    function fillCfg() {
      const sv = s.value || {};
      const top = sum.value || {}; // 关联 echo 与 conf_name 在 summary 顶层（不在 summary 子对象内）
      cfg.start = sv.start_pattern || "";
      cfg.end = sv.end_pattern || "";
      cfg.key = sv.key_pattern || "";
      cfg.scene_sort = sv.scene_sort || "";
      cfg.conf_name = top.conf_name || "";
      cfg.join_enabled = !!top.join_enabled;
      fillJoinForm(cfg, CUSTOM_JOIN_FIELDS, top, !!top.join_enabled);
    }
    async function saveAsCf() {
      const nick = await askInput({ title: "保存为自定义格式对比配置",
        message: "把当前作业的段起止 / 主键 / 场次排序 / 关联补充另存为命名配置",
        value: cfg.conf_name || (sum.value && sum.value.label) || "", placeholder: "配置名称" });
      if (nick === null) return;
      if (!nick.trim()) { notify("配置名称不能为空", "error"); return; }
      try {
        const body = { nickname: nick.trim(), start_pattern: cfg.start, end_pattern: cfg.end,
          key_pattern: cfg.key, scene_sort: cfg.scene_sort,
          source_a: (sum.value && sum.value.source_a) || "", source_b: (sum.value && sum.value.source_b) || "",
          label: (sum.value && sum.value.label) || "" };
        Object.assign(body, joinBodyFields(cfg, CUSTOM_JOIN_FIELDS));
        await jpost("/api/custom-configs", body);
        cfg.conf_name = nick.trim();
        if (sum.value) sum.value.conf_name = nick.trim();
        notify("配置已保存：" + nick.trim());
      } catch (e) { notify(e.message, "error"); }
    }
    async function rerunNicknames() {
      cfgErr.value = ""; cfgBusy.value = true;
      try {
        const ok = await askConfirm("确认以当前配置重跑本批次所有同昵称的段对比任务？各任务旧结果将被清空。",
            { okText: "重跑" });
        if (!ok) return;
        const body = {};
        if (cfgEditing.value) {
          body.start = cfg.start; body.end = cfg.end; body.key = cfg.key;
          body.scene_sort = cfg.scene_sort;
          body.conf_name = cfg.conf_name || null;
          Object.assign(body, joinBodyFields(cfg, CUSTOM_JOIN_FIELDS));
        }
        const r = await jpost(`/api/custom-jobs/${props.jobId}/rerun-nicknames`, body);
        cfgEditing.value = false;
        notify("已重跑同昵称 " + (r.count || 0) + " 个段对比任务"
            + ((r.skipped_running || []).length ? "（进行中的已跳过）" : ""), "ok");
        sum.value = null; zoneNonce.value++;
        load();
      } catch (e) { cfgErr.value = e.message; }
      finally { cfgBusy.value = false; }
    }
    return { sum, s, fileName, exportHref, REPORT_STATUS, sourceA, sourceB, scrollSyncOn, toggleScrollSync,
             cfg, cfgEditing, cfgBusy, cfgErr, rerunNicknames, saveAsCf, zoneNonce, joinMeta, linkSummaryLine, goBack: () => emit("back") };
  },
  template: `
  <div v-if="sum">
    <PageHeader back-text="返回批次" @back="goBack" :title="sum.label || '自定义格式对比结果'">
      <template #meta>
        <span class="jid">{{ fileName(sum.file_a) }} ↔ {{ fileName(sum.file_b) }}</span>
        <span class="badge-status" :class="sum.status">{{ REPORT_STATUS[sum.status] || sum.status }}</span>
      </template>
      <template #actions>
        <button class="mini-btn sync-toggle" :class="{ off: !scrollSyncOn }" @click="toggleScrollSync"
                :title="scrollSyncOn ? '明细展开后 A/B 两侧横向滚动联动中；点击改为两侧独立滚动' : '当前两侧独立滚动；点击恢复联动'">
          {{ scrollSyncOn ? '🔗 两侧联动：开' : '🔗 两侧联动：关' }}</button>
        <a class="mini-btn" :href="exportHref"
           title="仅导出有差异段（一条差异行一行）与单侧段（整段一条）">⬇ 导出差异 CSV</a>
      </template>
    </PageHeader>
    <div class="card" v-if="sum.status === 'error'">
      <div class="card-head">❌ 对比失败</div>
      <div class="card-body"><div class="error-box">{{ sum.error }}</div></div>
    </div>
    <template v-else>
      <div class="card">
        <div class="card-head">📐 对比概览</div>
        <div class="card-body" v-if="s">
          <div class="summary-metrics">
            <div class="metric total"><div class="num">{{ s.segments_a }}</div><div class="lbl">段数 {{ sourceA }}</div></div>
            <div class="metric total"><div class="num">{{ s.segments_b }}</div><div class="lbl">段数 {{ sourceB }}</div></div>
            <div class="metric"><div class="num">{{ s.equal }}</div><div class="lbl">完全一致</div></div>
            <div class="metric diff"><div class="num">{{ s.diff }}</div><div class="lbl">有差异</div></div>
            <div class="metric only"><div class="num">{{ s.only_a }}</div><div class="lbl">仅{{ sourceA }}有</div></div>
            <div class="metric only"><div class="num">{{ s.only_b }}</div><div class="lbl">仅{{ sourceB }}有</div></div>
            <div class="metric" :class="{ diff: s.key_miss_a + s.key_miss_b > 0 }"><div class="num">{{ s.key_miss_a + s.key_miss_b }}</div><div class="lbl">主键未命中段({{ sourceA }}+{{ sourceB }})</div></div>
          </div>
          <div style="margin-top:10px;font-size:12px;color:var(--text-soft);">
            <div>段起始：<code>{{ s.start_pattern }}</code>；段结束：<code>{{ s.end_pattern || '（留空：到下一段起始前）' }}</code>；主键：<code>{{ s.key_pattern || '（未配置：按段全文精确匹配）' }}</code></div>
            <div style="margin-top:4px;">场次排序：<code>{{ s.scene_sort || '（未配置）' }}</code>（同时是跨段 :61 流水号的提取键来源）</div>
            <div style="margin-top:4px;" v-if="s.head_lines_a + s.head_lines_b + s.tail_lines_a + s.tail_lines_b">
              段外残行：文件头 {{ sourceA }} {{ s.head_lines_a }} / {{ sourceB }} {{ s.head_lines_b }} 行；文件尾 {{ sourceA }} {{ s.tail_lines_a }} / {{ sourceB }} {{ s.tail_lines_b }} 行（已参与对照）
            </div>
          </div>
          <div v-if="s.scene61" style="margin-top:10px;">
            <div style="font-weight:600;font-size:13px;padding-bottom:6px;">🔀 跨段 :61 流水核对</div>
            <div class="summary-metrics">
              <div class="metric total"><div class="num">{{ s.scene61.blocks_a }}</div><div class="lbl">:61 块 {{ sourceA }}</div></div>
              <div class="metric total"><div class="num">{{ s.scene61.blocks_b }}</div><div class="lbl">:61 块 {{ sourceB }}</div></div>
              <div class="metric"><div class="num">{{ s.scene61.equal }}</div><div class="lbl">完全一致</div></div>
              <div class="metric diff"><div class="num">{{ s.scene61.diff }}</div><div class="lbl">有差异</div></div>
              <div class="metric only"><div class="num">{{ s.scene61.only_a }}</div><div class="lbl">仅{{ sourceA }}有</div></div>
              <div class="metric only"><div class="num">{{ s.scene61.only_b }}</div><div class="lbl">仅{{ sourceB }}有</div></div>
              <div class="metric" :class="{ diff: s.scene61.key_missing_a + s.scene61.key_missing_b > 0 }"><div class="num">{{ s.scene61.key_missing_a + s.scene61.key_missing_b }}</div><div class="lbl">流水号未提取</div></div>
              <div class="metric" :class="{ diff: s.scene61.owner_missing_a + s.scene61.owner_missing_b > 0 }"><div class="num">{{ s.scene61.owner_missing_a + s.scene61.owner_missing_b }}</div><div class="lbl">归属主键未提取</div></div>
              <div class="metric" :class="{ diff: s.scene61.ambiguous_a + s.scene61.ambiguous_b > 0 }"><div class="num">{{ s.scene61.ambiguous_a + s.scene61.ambiguous_b }}</div><div class="lbl">重复身份块</div></div>
            </div>
          </div>
          <div v-if="s.warnings && s.warnings.length" class="no-rule" style="margin-top:10px;">
            ⚠ 解析提示：{{ [...new Set(s.warnings)].join('；') }}
          </div>
          <div v-if="joinMeta" class="join-line" style="margin-top:10px;">
            {{ linkSummaryLine(joinMeta, '自定义格式') }}
            <span class="join-err" v-if="joinMeta.error">⚠ {{ joinMeta.error }}</span>
          </div>
        </div>
      </div>

      <div class="card" v-if="s">
        <div class="card-head">⚙️ 对比配置（重跑同昵称用）
          <div class="head-actions">
            <button v-if="!cfgEditing" class="mini-btn" @click="cfgEditing = true">编辑</button>
            <button v-else class="mini-btn" @click="cfgEditing = false">取消</button>
            <button class="mini-btn" @click="saveAsCf" :disabled="cfgBusy"
                    title="把当前作业配置（含关联补充）另存为命名配置，可在配置管理页维护">💾 保存为自定义配置</button>
            <button class="mini-btn" @click="rerunNicknames" :disabled="cfgBusy"
                    title="以当前配置重跑本批次所有同昵称的段对比任务（编辑后以修改后配置执行；进行中的任务自动跳过）">
              {{ cfgBusy ? '提交中…' : '↻ 重跑同昵称' }}</button>
          </div>
        </div>
        <div class="card-body">
          <div class="form-grid">
            <div class="field mono"><label>段起始正则</label>
              <input v-model="cfg.start" :readonly="!cfgEditing" /></div>
            <div class="field mono"><label>段结束正则（可空）</label>
              <input v-model="cfg.end" :readonly="!cfgEditing" /></div>
            <div class="field mono"><label>主键正则（可空）</label>
              <input v-model="cfg.key" :readonly="!cfgEditing" /></div>
            <div class="field mono"><label>场次排序（可空；① 1,21~36 ② /[0-9]{9}/）</label>
              <input v-model="cfg.scene_sort" :readonly="!cfgEditing"
                     placeholder="留空=不排序；多组用 ; 分隔" /></div>
            <div class="field"><label>配置名称（可空，conf_name）</label>
              <input v-model="cfg.conf_name" :readonly="!cfgEditing" placeholder="如 MT950 对账标准配置" /></div>
          </div>
          <div class="join-form-box" style="margin-top:10px;" v-if="cfgEditing || cfg.join_enabled">
            <div class="jfb-head">🔗 文本连接对比 · 双向外联补充（差异只高亮，不改段状态与统计）
              <label v-if="cfgEditing" style="display:inline-flex;align-items:center;gap:6px;margin-left:10px;font-weight:400;">
                <input type="checkbox" v-model="cfg.join_enabled" />启用关联
              </label>
              <span class="hint">补充内容作为段尾新行追加展示；外联文件命名规则支持 {key} 占位</span>
            </div>
            <div class="form-grid" v-if="cfgEditing || cfg.join_enabled">
              <div class="field mono"><label>关联键提取式（可空 = 用段主键）</label>
                <input v-model="cfg.join_key_pattern" :readonly="!cfgEditing" placeholder="留空用段主键" spellcheck="false" /></div>
              <div class="field mono"><label>:61 场次关联键提取式（可空回退场排序键）</label>
                <input v-model="cfg.join_scene61_key_pattern" :readonly="!cfgEditing" placeholder="可空回退场排序键" spellcheck="false" /></div>
              <div class="field mono"><label>命名规则模板（支持 {key}、通配）</label>
                <input v-model="cfg.join_file_pattern" :readonly="!cfgEditing" placeholder="如 REF_{key}.txt" spellcheck="false" /></div>
              <div class="field"><label>外联目录 A</label>
                <input v-model="cfg.join_dir_a" :readonly="!cfgEditing" placeholder="可空" spellcheck="false" /></div>
              <div class="field"><label>外联目录 B</label>
                <input v-model="cfg.join_dir_b" :readonly="!cfgEditing" placeholder="可空" spellcheck="false" /></div>
              <div class="field"><label>外联内键栏位（留空直接取首条）</label>
                <input v-model="cfg.join_target_key_seq" :readonly="!cfgEditing" placeholder="如 1" /></div>
              <div class="field"><label>取数列（多列 / 分隔）</label>
                <input v-model="cfg.join_fetch_seq" :readonly="!cfgEditing" placeholder="如 2/3" /></div>
              <div class="field"><label>补充区标签（可空）</label>
                <input v-model="cfg.join_label" :readonly="!cfgEditing" placeholder="如 客户信息" /></div>
              <div class="field"><label>外联分隔符（可空默认「 | 」）</label>
                <input v-model="cfg.join_delimiter" :readonly="!cfgEditing" placeholder="留空默认  |  " spellcheck="false" /></div>
              <div class="field"><label>外联编码（可空 = auto）</label>
                <input v-model="cfg.join_encoding" :readonly="!cfgEditing" placeholder="auto" spellcheck="false" /></div>
              <div class="field"><label>外联尾部前缀（可空默认 |||||）</label>
                <input v-model="cfg.join_trailer_prefix" :readonly="!cfgEditing" placeholder="留空默认 |||||" spellcheck="false" /></div>
            </div>
          </div>
          <div v-if="cfgErr" class="error-box" style="margin-top:8px;">{{ cfgErr }}</div>
          <p class="hint" style="margin:8px 0 0;">场次排序语法：①「行号,起~止」（段内第 N 行的字符区间，多组用 ; 分隔）；②「/正则/」（场次块内首个命中，取捕获组1或整命中）。标签行（:61:、:62F:、:28C: 等）各自成块，块 = 标签行 + 其后续非标签行（续行）；仅同标签的连续块（如各 :61: 块）之间重排，其他块相对顺序不变。配置了主键 + 场次排序时，额外生成独立的「跨段 :61 流水核对」结果区：以（归属主键, 场次排序键提取值）为流水身份跨段配对；流水号/归属缺失的块单侧输出，同组重复时先消去完全相同的块、余量按差异行数最少优先配对，仍余下的记单侧不匹配。</p>
        </div>
      </div>

      <ReportZone :job-id="jobId" base="custom-jobs" section="segment" zone="diff" title="段差异（主键相同、内容不同）" tone="diff"
                  :default-open="true" :source-a="sourceA" :source-b="sourceB" :initial-total="s ? s.diff : null" :join="joinMeta" :key="'cd' + jobId + '-' + zoneNonce" />
      <ReportZone :job-id="jobId" base="custom-jobs" section="segment" zone="unmatched" title="段 · 单侧不匹配（按主键配对后多余/缺失）" tone="unmatched"
                  :default-open="true" :source-a="sourceA" :source-b="sourceB" :initial-total="s ? (s.only_a + s.only_b) : null" :join="joinMeta" :key="'cu' + jobId + '-' + zoneNonce" />
      <ReportZone :job-id="jobId" base="custom-jobs" section="segment" zone="equal" title="段 · 完全一致" tone="equal"
                  :default-open="false" :source-a="sourceA" :source-b="sourceB" :initial-total="s ? s.equal : null" :join="joinMeta" :key="'ce' + jobId + '-' + zoneNonce" />
      <template v-if="s.scene61">
        <ReportZone :job-id="jobId" base="custom-jobs" section="scene61" zone="diff" title="跨段 :61 流水 · 有差异（按归属主键+流水号配对）" tone="diff"
                    :default-open="true" :source-a="sourceA" :source-b="sourceB" :initial-total="s.scene61.diff" :join="joinMeta" :key="'6d' + jobId + '-' + zoneNonce" />
        <ReportZone :job-id="jobId" base="custom-jobs" section="scene61" zone="unmatched" title="跨段 :61 流水 · 单侧不匹配（流水号/归属缺失，或重复身份余量）" tone="unmatched"
                    :default-open="true" :source-a="sourceA" :source-b="sourceB"
                    :initial-total="s.scene61.only_a + s.scene61.only_b" :join="joinMeta" :key="'6u' + jobId + '-' + zoneNonce" />
        <ReportZone :job-id="jobId" base="custom-jobs" section="scene61" zone="equal" title="跨段 :61 流水 · 完全一致" tone="equal"
                    :default-open="false" :source-a="sourceA" :source-b="sourceB" :initial-total="s.scene61.equal" :join="joinMeta" :key="'6e' + jobId + '-' + zoneNonce" />
      </template>
    </template>
  </div>
  <div v-else class="loading">加载中…</div>`,
};

/* ---------- 普通文本比对：目录/文件路径 + 每行字符位置区间主键 + 整行逐字比对 ---------- */
const TextLinePage = {
  emits: ["open-batch"],
  props: ["encodings"],
  setup(props, { emit }) {
    const mode = ref("path");
    const form = reactive({ key_positions: "", file_regex: "", group: "", encoding_a: "auto", encoding_b: "auto",
                            dir_a: "", dir_b: "", label: "", source_a: "", source_b: "", join_enabled: false });
    COMMON_JOIN_FIELDS.forEach(k => { form[k] = ""; });
    const up = reactive({ files_a: [], files_b: [] });
    const busy = ref(false); const err = ref("");
    const cfgs = ref([]); const cfgNick = ref("");
    const groupNick = ref(""); // 按配置组对比：选中组名非空即组模式
    const groupMode = computed(() => !!groupNick.value);
    const groups = computed(() => [...new Set((cfgs.value || [])
        .map(c => c.group_name).filter(g => g && g.trim()))]);
    function onFiles(ev, target) { up[target] = Array.from(ev.target.files); }
    async function loadConfigs() {
      try { cfgs.value = (await api("/api/textline-configs")).configs || []; } catch (e) {}
    }
    onMounted(loadConfigs);
    function applyCfg(c) {
      form.key_positions = c.key_positions || "";
      form.file_regex = c.file_regex || "";
      form.group = c.group_name || "";
      form.encoding_a = c.encoding_a || "auto";
      form.encoding_b = c.encoding_b || "auto";
      form.source_a = c.source_a || "";
      form.source_b = c.source_b || "";
      if (c.label) form.label = c.label;
      const j = c.join || null;
      form.join_enabled = !!(j && (j.file_pattern || j.filePattern));
      if (j && form.join_enabled) {
        form.join_file_pattern = j.file_pattern || j.filePattern || "";
        form.join_fetch_seq = seqFromCols(j.fetch_columns || j.fetchColumns);
        form.join_target_key_seq = seqFromCols(j.target_key_columns || j.targetKeyColumns);
        form.join_dir_a = j.dir_a || j.dirA || "";
        form.join_dir_b = j.dir_b || j.dirB || "";
        form.join_label = j.label || "";
        form.join_delimiter = j.delimiter || "";
        form.join_encoding = j.encoding || "";
        form.join_trailer_prefix = j.trailer_prefix || j.trailerPrefix || "";
      } else fillJoinForm(form, COMMON_JOIN_FIELDS, null, false);
      err.value = "";
      notify("已载入配置「" + c.nickname + "」");
    }
    async function loadCfg() {
      if (!cfgNick.value) return;
      try { applyCfg((await api("/api/textline-configs/get?nickname=" + encodeURIComponent(cfgNick.value))).config); }
      catch (e) { notify(e.message, "error"); }
    }
    async function saveCfg() {
      const nick = await askInput({ title: "保存普通文本比对配置", message: "为当前主键区间/文件名正则/编码/来源命名配置", value: cfgNick.value, placeholder: "配置名称" });
      if (nick === null) return;
      if (!nick.trim()) { notify("配置名称不能为空", "error"); return; }
      try {
        await jpost("/api/textline-configs", {
          nickname: nick.trim(), key_positions: form.key_positions || "",
          file_regex: form.file_regex || "", group_name: form.group || "",
          encoding_a: form.encoding_a || "auto", encoding_b: form.encoding_b || "auto",
          source_a: form.source_a || "", source_b: form.source_b || "", label: form.label || "",
          ...joinBodyFields(form, COMMON_JOIN_FIELDS),
        });
        cfgNick.value = nick.trim();
        await loadConfigs();
        notify("配置已保存：" + nick.trim() + (form.group ? "（组：" + form.group + "）" : ""));
      } catch (e) { notify(e.message, "error"); }
    }
    async function delCfg() {
      if (!cfgNick.value) { notify("请先选择要删除的配置", "error"); return; }
      if (!(await askConfirm("确认删除配置「" + cfgNick.value + "」？", { danger: true }))) return;
      try {
        await api("/api/textline-configs?nickname=" + encodeURIComponent(cfgNick.value), { method: "DELETE" });
        cfgNick.value = ""; await loadConfigs();
        notify("配置已删除");
      } catch (e) { notify(e.message, "error"); }
    }
    function payload(dirA, dirB) {
      // 组模式：参数全部来自组内配置，仅传组名 + 路径 + 标签
      if (groupMode.value) {
        return { config_group: groupNick.value, dir_a: dirA, dir_b: dirB, label: form.label || null };
      }
      return {
        key_positions: form.key_positions || null, file_regex: form.file_regex || null,
        encoding_a: form.encoding_a || null, encoding_b: form.encoding_b || null,
        dir_a: dirA, dir_b: dirB, label: form.label || null,
        source_a: form.source_a || null, source_b: form.source_b || null,
        ...joinBodyFields(form, COMMON_JOIN_FIELDS),
      };
    }
    async function submitPath() {
      err.value = "";
      if (!form.dir_a || !form.dir_b) { err.value = "请填写文本路径 A / B（目录或单个文件）"; return; }
      busy.value = true;
      try {
        const r = await jpost("/api/textline-compare", payload(form.dir_a, form.dir_b));
        emit("open-batch", r.batch_id);
      } catch (e) { err.value = e.message; } finally { busy.value = false; }
    }
    async function submitUpload() {
      err.value = "";
      if (!up.files_a.length || !up.files_b.length) { err.value = "请选择 A / B 两侧文本文件"; return; }
      busy.value = true;
      try {
        const fd = new FormData();
        up.files_a.forEach(f => fd.append("files_a", f));
        up.files_b.forEach(f => fd.append("files_b", f));
        const r = await api("/api/textline-compare/upload", { method: "POST", body: fd });
        const r2 = await jpost("/api/textline-compare", payload(r.dir_a, r.dir_b));
        emit("open-batch", r2.batch_id);
      } catch (e) { err.value = e.message; } finally { busy.value = false; }
    }
    return { mode, form, up, busy, err, cfgs, cfgNick, groupNick, groupMode, groups,
             onFiles, loadCfg, saveCfg, delCfg,
             submitPath, submitUpload, encs: computed(() => props.encodings || ["auto", "utf-8"]) };
  },
  template: `
  <div>
    <PageHeader title="普通文本比对" sub="目录/文件路径指定文本，按每行字符位置区间提取主键配对，整行逐字核对（不触发 AI 分析）" />
    <div class="card">
      <div class="card-head">📄 新建普通文本比对（逐行主键配对 · 整行逐字比对）</div>
      <div class="card-body">
        <div class="star-filter" style="margin-bottom:12px;">
          <button :class="{active: mode==='path'}" @click="mode='path'">📁 设置比对路径</button>
          <button :class="{active: mode==='upload'}" @click="mode='upload'">⬆ 上传文件对比</button>
        </div>

        <div class="section-title">对比配置</div>
        <div class="form-grid" style="grid-template-columns:repeat(2,minmax(0,1fr));margin-bottom:14px;">
          <label class="field">命名配置（载入复用 · 另存当前项）
            <div style="display:flex;gap:8px;">
              <select v-model="cfgNick" style="flex:1;" @change="loadCfg">
                <option value="">（未选择：直接在下方填写参数）</option>
                <option v-for="c in cfgs" :key="c.nickname" :value="c.nickname">{{ c.nickname }}<template v-if="c.group_name"> · 组:{{ c.group_name }}</template></option>
              </select>
              <button class="mini-btn" style="align-self:center;" @click="saveCfg" title="将当前主键区间/文件名正则/编码/来源保存为命名配置">💾 保存</button>
              <button class="mini-btn" style="align-self:center;" @click="delCfg" :disabled="!cfgNick" title="删除选中的命名配置">🗑 删除</button>
            </div>
          </label>
          <label class="field">配置组选择（整组提交：按组内各配置的文件名正则圈定文本自动纳入核对）
            <select v-model="groupNick">
              <option value="">（不按组：使用下方单条参数）</option>
              <option v-for="g in groups" :key="g" :value="g">配置组：{{ g }}（{{ cfgs.filter(c => c.group_name === g).length }} 条配置）</option>
            </select>
          </label>
        </div>

        <div class="section-title">匹配参数<span v-if="groupMode" style="font-weight:400;color:var(--text-faint);">（已选配置组——参数由组内配置决定，此处忽略）</span></div>
        <div class="form-grid" style="grid-template-columns:repeat(2,minmax(0,1fr));margin-bottom:14px;">
          <label class="field">主键字符位置区间（可空 = 整行作主键；1-based，如 3-5；多区间 1-3,8-10）
            <input v-model="form.key_positions" placeholder="如 3-5（每行第 3~5 位字符作主键）" spellcheck="false" :disabled="groupMode" />
          </label>
          <label class="field">文件名筛选（可空 = 全部；支持正则或 * ? 通配，逻辑名或原始文件名任一命中即纳入，如 01A*0D.sx1.gz.*）
            <input v-model="form.file_regex" placeholder="如 01A*0D.sx1.gz.* 或 ^TRXDTA.*\.dat$ 或 *ATMP*" spellcheck="false" :disabled="groupMode" />
          </label>
          <label class="field">A 侧编码
            <select v-model="form.encoding_a" :disabled="groupMode"><option v-for="e in encs" :value="e">{{ e }}</option></select>
          </label>
          <label class="field">B 侧编码
            <select v-model="form.encoding_b" :disabled="groupMode"><option v-for="e in encs" :value="e">{{ e }}</option></select>
          </label>
        </div>

        <div class="section-title">文本来源</div>
        <div class="form-grid" style="grid-template-columns:repeat(2,minmax(0,1fr));margin-bottom:14px;">
          <label class="field">文本路径 A（旧）
            <input v-if="mode==='path'" v-model="form.dir_a" placeholder="目录（目录下文本统一比对）或单个文件路径" spellcheck="false" />
            <input v-else type="file" multiple @change="onFiles($event,'files_a')" />
          </label>
          <label class="field">文本路径 B（新）
            <input v-if="mode==='path'" v-model="form.dir_b" placeholder="按同名/同逻辑名配对（压缩文件解压后参与）" spellcheck="false" />
            <input v-else type="file" multiple @change="onFiles($event,'files_b')" />
          </label>
        </div>

        <div class="section-title">批次标识</div>
        <div class="form-grid" style="grid-template-columns:repeat(3,minmax(0,1fr));margin-bottom:14px;">
          <label class="field">批次标签（可选，显示在批次任务中）
            <input v-model="form.label" placeholder="如 日报文本核对" />
          </label>
          <label class="field">A 来源名称（可选，替代“A”显示于总结报告）
            <input v-model="form.source_a" placeholder="默认 A，如 旧线/IBM" :disabled="groupMode" />
          </label>
          <label class="field">B 来源名称（可选，替代“B”显示于总结报告）
            <input v-model="form.source_b" placeholder="默认 B，如 新线/X86" :disabled="groupMode" />
          </label>
        </div>
        <div class="join-form-box" :class="{ 'is-dim': groupMode }" style="margin-top:10px;" v-if="!groupMode || form.join_enabled">
          <div class="jfb-head">🔗 文本连接对比 · 双向外联补充（可选，随命名配置保存复用）
            <label style="display:inline-flex;align-items:center;gap:6px;margin-left:10px;font-weight:400;">
              <input type="checkbox" v-model="form.join_enabled" :disabled="groupMode" />启用关联
            </label>
            <span class="hint">以行主键在各侧外联目录按命名规则匹配外联文本；补充内容作为原文下方的新行展示，外联差异只高亮不改变行状态与计数</span>
          </div>
          <div class="form-grid" v-if="form.join_enabled">
            <label class="field">命名规则模板（必填；支持 {key} 占位、* ? 通配、真 gzip 解压）
              <input v-model="form.join_file_pattern" :disabled="groupMode" placeholder="如 REF_{key}.txt" spellcheck="false" />
            </label>
            <label class="field">取数列（外联文本 1-based 列号，多列 / 分隔；必填）
              <input v-model="form.join_fetch_seq" :disabled="groupMode" placeholder="如 2/3" />
            </label>
            <label class="field">外联内键栏位（外联文本 1-based 列号；留空 = 不按内键过滤直接取首条）
              <input v-model="form.join_target_key_seq" :disabled="groupMode" placeholder="如 1（可空）" />
            </label>
            <label class="field">补充区标签（可空）
              <input v-model="form.join_label" :disabled="groupMode" placeholder="如 客户信息" />
            </label>
            <label class="field">外联目录 A（留空 = A 文本所在目录）
              <input v-model="form.join_dir_a" :disabled="groupMode" placeholder="可空" spellcheck="false" />
            </label>
            <label class="field">外联目录 B（留空 = B 文本所在目录）
              <input v-model="form.join_dir_b" :disabled="groupMode" placeholder="可空" spellcheck="false" />
            </label>
            <label class="field">外联分隔符（留空默认「 | 」）
              <input v-model="form.join_delimiter" :disabled="groupMode" placeholder="留空默认  |  " spellcheck="false" />
            </label>
            <label class="field">外联编码（留空 = auto）
              <input v-model="form.join_encoding" :disabled="groupMode" placeholder="auto" spellcheck="false" />
            </label>
            <label class="field">外联尾部前缀（留空默认 |||||）
              <input v-model="form.join_trailer_prefix" :disabled="groupMode" placeholder="留空默认 |||||" spellcheck="false" />
            </label>
          </div>
        </div>
        <div class="btn-row" style="margin-top:4px;">
          <button v-if="mode==='path'" class="btn primary" :disabled="busy" @click="submitPath">{{ busy ? '提交中…' : (groupMode ? '按配置组开始比对' : '开始整行比对') }}</button>
          <button v-else class="btn primary" :disabled="busy" @click="submitUpload">{{ busy ? '上传并比对中…' : (groupMode ? '上传并按配置组比对' : '上传并开始整行比对') }}</button>
          <span class="count" style="align-self:center;">{{ groupMode ? '按组：文本按文件名筛选（正则∨通配，逻辑名∨原始名）命中组内配置自动纳入核对（作业带配置昵称）' : '主键 = 每行区间提取字符串；命中行整行逐字符比对，逐字符高亮差异' }}</span>
        </div>
        <div class="error-box" v-if="err">{{ err }}</div>
      </div>
    </div>
  </div>`,
};

/* 普通文本比对批次详情：总览 + 子作业（行数/匹配统计）。 */
const TextLineBatchView = {
  emits: ["open", "back", "summary"],
  props: ["batchId"],
  setup(props, { emit }) {
    const ov = ref(null); const q = ref(""); let timer = null; let stopped = false;
    async function load() {
      if (stopped) return;
      try {
        ov.value = await api("/api/batches/" + props.batchId);
        const running = (ov.value.children || []).some(c => c.status === "pending" || c.status === "running");
        if (running) timer = setTimeout(load, 2000);
      } catch (e) {}
    }
    onMounted(load);
    onBeforeUnmount(() => { stopped = true; clearTimeout(timer); });
    const children = computed(() => {
      const ql = q.value.trim().toLowerCase();
      let list = (ov.value && ov.value.children) || [];
      return !ql ? list : list.filter(c =>
        ((c.label || "") + baseName2(c.file_a)).toLowerCase().includes(ql));
    });
    async function editLabel() {
      const cur = (ov.value && ov.value.batch && ov.value.batch.label) || "";
      const v = await askInput({ title: "设置批次标签", message: "留空即清除标签", value: cur, placeholder: "标签内容" });
      if (v === null) return;
      try { await jpost("/api/batches/" + props.batchId + "/label", { label: v });
            if (ov.value && ov.value.batch) ov.value.batch.label = v; }
      catch (e) { notify(e.message, "error"); }
    }
    function baseName2(p) { return (p || "").split(/[\\/]/).pop(); }
    const pgChildren = usePager(() => children.value, 100);
    watch(q, () => pgChildren.reset());
    const srcA = computed(() => {
      for (const c of (ov.value && ov.value.children) || []) {
        const s = (c.config || {}).source_a;
        if (s && s !== "A") return s;
      }
      return "A";
    });
    // config_source（JSON 行）转友好文案：主键区间 + 编码
    const cfgText = computed(() => {
      const raw = (ov.value && ov.value.batch && ov.value.batch.config_source) || "";
      try {
        const j = JSON.parse(raw);
        return (j.keypos ? "主键区间 " + j.keypos : "整行作主键")
            + " · 编码 " + (j.enca || "auto") + " / " + (j.encb || "auto");
      } catch (e) {
        return raw;
      }
    });
    const srcB = computed(() => {
      for (const c of (ov.value && ov.value.children) || []) {
        const s = (c.config || {}).source_b;
        if (s && s !== "B") return s;
      }
      return "B";
    });
    return { ov, q, children, pgChildren, fmtTime, baseName: baseName2, editLabel, REPORT_STATUS, srcA, srcB, cfgText,
             open: (id) => emit("open", id), goBack: () => emit("back") };
  },
  template: `
  <div v-if="ov">
    <PageHeader back-text="返回普通文本比对" @back="goBack" title="普通文本比对批次">
      <template #meta>
        <span class="jid">{{ ov.batch.batch_id }}</span>
        <span class="group-badge" v-if="ov.batch.label">🏷 {{ ov.batch.label }}</span>
        <button class="mini-btn" @click="editLabel">{{ ov.batch.label ? '改标签' : '加标签' }}</button>
        <span class="badge-status" :class="ov.status">{{ REPORT_STATUS[ov.status] || ov.status }}</span>
      </template>
      <template #actions>
        <button class="mini-btn" @click="$emit('summary')"
                title="打开批次情况总结（概览 / 偏离度 Top / 关注字段监测，可下载 HTML）">📋 批次情况总结</button>
      </template>
    </PageHeader>
    <div class="card">
      <div class="card-head">📄 批次概况</div>
      <div class="card-body">
        <div class="summary-metrics">
          <div class="metric total"><div class="num">{{ ov.total_files }}</div><div class="lbl">文件数</div></div>
          <div class="metric diff"><div class="num">{{ ov.diff_files }}</div><div class="lbl">存在差异</div></div>
          <div class="metric"><div class="num">{{ ov.done }}</div><div class="lbl">已完成</div></div>
        </div>
        <div style="margin-top:12px;font-size:12px;color:var(--text-soft);">
          {{ srcA }}：{{ ov.batch.dir_a }}<br/>{{ srcB }}：{{ ov.batch.dir_b }}<br/>{{ cfgText }}
        </div>
        <div v-if="ov.batch.no_rule_files && ov.batch.no_rule_files.length" class="no-rule" style="margin-top:10px;">
          ⚠ 未纳入核对 {{ ov.batch.no_rule_files.length }} 条：<FoldHint :text="ov.batch.no_rule_files.join('；')" />
        </div>
      </div>
    </div>
    <DiscardCard :batch-id="ov.batch.batch_id" />
    <div class="card">
      <div class="card-head">📄 整行比对结果（点击查看单文件详情）
        <div class="head-actions">
          <ListPager :page="pgChildren.page" :pages="pgChildren.pages" :total="pgChildren.total" :size="pgChildren.size"
                     @go="pgChildren.go" @resize="pgChildren.resize" />
        </div>
      </div>
      <div class="card-body" style="padding:12px 18px;">
        <div class="field"><input v-model="q" placeholder="🔎 按文件名模糊搜索" /></div>
      </div>
      <div>
        <div class="empty" v-if="!children.length">无匹配文本</div>
        <div class="job-row" v-for="c in pgChildren.paged" :key="c.job_id" @click="open(c.job_id)">
          <span class="jid">{{ baseName(c.file_a) }}</span>
          <span class="badge-status" :class="c.status">{{ REPORT_STATUS[c.status] || c.status }}</span>
          <span v-if="c.error" class="count" style="color:var(--diff-bar);" :title="c.error">✗ {{ c.error }}</span>
          <span class="count" v-else-if="c.summary">
            行数 {{ c.summary.equal + c.summary.diff + c.summary.only_a }}↔{{ c.summary.equal + c.summary.diff + c.summary.only_b }} ·
            一致 {{ c.summary.equal }} · 有差异 <b style="color:var(--diff-bar)">{{ c.summary.diff }}</b> ·
            仅{{ srcA }} {{ c.summary.only_a }} / 仅{{ srcB }} {{ c.summary.only_b }}
          </span>
        </div>
      </div>
    </div>
  </div>
  <div v-else class="loading">加载中…</div>`,
};

/* 普通文本比对结果页：摘要卡（行数/匹配统计/配置回显）+ 行差异分区（逐字符高亮）。 */
const TextLineResultView = {
  components: { ReportZone },
  emits: ["back"],
  props: ["jobId"],
  setup(props, { emit }) {
    const { scrollSyncOn, toggle: toggleScrollSync } = useScrollSyncToggle();
    const sum = ref(null); let timer = null;
    const zoneNonce = ref(0); // 重跑后强制差异分区重挂载
    async function load() {
      try {
        sum.value = await api(`/api/textline-jobs/${props.jobId}/summary`);
        const st = sum.value.status;
        if (st === "pending" || st === "running") timer = setTimeout(load, 2000);
        else if (s.value) fillCfg();
      } catch (e) {}
    }
    onMounted(load);
    const s = computed(() => (sum.value && sum.value.summary) || null);
    const fileName = (p) => (p || "").split(/[\\/]/).pop();
    const exportHref = computed(() => `/api/textline-jobs/${props.jobId}/export`);
    const sourceA = computed(() => (sum.value && sum.value.source_a) || "A");
    const sourceB = computed(() => (sum.value && sum.value.source_b) || "B");

    // ---- 配置修改 + 重跑（需求⑤：普通文本对比 → 重跑批次下全部文本对比任务） ----
    const cfg = reactive({ key_positions: "", encoding_a: "auto", encoding_b: "auto", join_enabled: false });
    COMMON_JOIN_FIELDS.forEach(k => { cfg[k] = ""; });
    const cfgEditing = ref(false); const cfgBusy = ref(false); const cfgErr = ref("");
    const joinMeta = computed(() => (sum.value && sum.value.join_meta) || null);
    function fillCfg() {
      cfg.key_positions = s.value.key_positions || (sum.value && sum.value.key_positions) || "";
      cfg.encoding_a = s.value.encoding_a || "auto";
      cfg.encoding_b = s.value.encoding_b || "auto";
      const top = sum.value || {};
      cfg.join_enabled = !!top.join_enabled;
      fillJoinForm(cfg, COMMON_JOIN_FIELDS, top, !!top.join_enabled);
    }
    async function rerunBatch() {
      cfgErr.value = ""; cfgBusy.value = true;
      try {
        const ok = await askConfirm("确认重跑本批次下全部普通文本对比任务？"
            + (cfgEditing.value ? "将以下方修改后的配置执行，各任务旧结果清空。" : "各任务旧结果将被清空。"),
            { okText: "重跑" });
        if (!ok) return;
        const body = {
          key_positions: cfgEditing.value ? cfg.key_positions : null,
          encoding_a: cfgEditing.value ? cfg.encoding_a : null,
          encoding_b: cfgEditing.value ? cfg.encoding_b : null,
        };
        if (cfgEditing.value) Object.assign(body, joinBodyFields(cfg, COMMON_JOIN_FIELDS));
        const r = await jpost(`/api/textline-jobs/${props.jobId}/rerun-nicknames`, body);
        cfgEditing.value = false;
        notify("已重跑本批次 " + (r.count || 0) + " 个文本对比任务"
            + ((r.skipped_running || []).length ? "（进行中的已跳过）" : ""), "ok");
        sum.value = null; zoneNonce.value++;
        load();
      } catch (e) { cfgErr.value = e.message; }
      finally { cfgBusy.value = false; }
    }
    return { sum, s, fileName, exportHref, REPORT_STATUS, sourceA, sourceB, scrollSyncOn, toggleScrollSync,
             cfg, cfgEditing, cfgBusy, cfgErr, rerunBatch, zoneNonce, joinMeta, linkSummaryLine, goBack: () => emit("back") };
  },
  template: `
  <div v-if="sum">
    <PageHeader back-text="返回批次" @back="goBack" :title="sum.label || '普通文本比对结果'">
      <template #meta>
        <span class="jid">{{ fileName(sum.file_a) }} ↔ {{ fileName(sum.file_b) }}</span>
        <span class="badge-status" :class="sum.status">{{ REPORT_STATUS[sum.status] || sum.status }}</span>
      </template>
      <template #actions>
        <button class="mini-btn sync-toggle" :class="{ off: !scrollSyncOn }" @click="toggleScrollSync"
                :title="scrollSyncOn ? '明细展开后 A/B 两侧横向滚动联动中；点击改为两侧独立滚动' : '当前两侧独立滚动；点击恢复联动'">
          {{ scrollSyncOn ? '🔗 两侧联动：开' : '🔗 两侧联动：关' }}</button>
        <a class="mini-btn" :href="exportHref"
           title="仅导出有差异行与单侧行（一条一行，整行原文）">⬇ 导出差异 CSV</a>
      </template>
    </PageHeader>
    <div class="card" v-if="sum.status === 'error'">
      <div class="card-head">❌ 对比失败</div>
      <div class="card-body"><div class="error-box">{{ sum.error }}</div></div>
    </div>
    <template v-else>
      <div class="card">
        <div class="card-head">📄 对比概览</div>
        <div class="card-body" v-if="s">
          <div class="summary-metrics">
            <div class="metric total"><div class="num">{{ s.total_a }}</div><div class="lbl">行数 {{ sourceA }}</div></div>
            <div class="metric total"><div class="num">{{ s.total_b }}</div><div class="lbl">行数 {{ sourceB }}</div></div>
            <div class="metric"><div class="num">{{ s.equal }}</div><div class="lbl">完全一致</div></div>
            <div class="metric diff"><div class="num">{{ s.diff }}</div><div class="lbl">有差异</div></div>
            <div class="metric only"><div class="num">{{ s.only_a }}</div><div class="lbl">仅{{ sourceA }}有</div></div>
            <div class="metric only"><div class="num">{{ s.only_b }}</div><div class="lbl">仅{{ sourceB }}有</div></div>
          </div>
          <div style="margin-top:10px;font-size:12px;color:var(--text-soft);">
            <div>主键区间：<code>{{ s.key_positions || '（未配置：整行作主键）' }}</code>；编码 {{ sourceA }}/{{ sourceB }}：<code>{{ s.encoding_a }} / {{ s.encoding_b }}</code></div>
            <div v-if="s.warnings && s.warnings.length" style="margin-top:4px;">⚠ {{ [...new Set(s.warnings)].join('；') }}</div>
          </div>
          <div v-if="joinMeta" class="join-line" style="margin-top:8px;">
            {{ linkSummaryLine(joinMeta, '普通文本') }}
            <span class="join-err" v-if="joinMeta.error">⚠ {{ joinMeta.error }}</span>
          </div>
        </div>
      </div>

      <div class="card" v-if="s">
        <div class="card-head">⚙️ 对比配置（重跑本批次用）
          <div class="head-actions">
            <button v-if="!cfgEditing" class="mini-btn" @click="cfgEditing = true">编辑</button>
            <button v-else class="mini-btn" @click="cfgEditing = false">取消</button>
            <button class="mini-btn" @click="rerunBatch" :disabled="cfgBusy"
                    title="重跑本批次下全部普通文本对比任务（编辑后以下方配置执行；进行中的任务自动跳过）">
              {{ cfgBusy ? '提交中…' : '↻ 重跑本批次全部文本' }}</button>
          </div>
        </div>
        <div class="card-body">
          <div class="form-grid">
            <div class="field mono"><label>主键区间 KEYPOS（留空 = 整行作键）</label>
              <input v-model="cfg.key_positions" :readonly="!cfgEditing" placeholder="如 1-3,8-10" /></div>
            <div class="field"><label>编码 {{ sourceA }}</label>
              <select v-model="cfg.encoding_a" :disabled="!cfgEditing"><option>auto</option><option>utf-8</option><option>gbk</option><option>gb18030</option><option>latin-1</option></select></div>
            <div class="field"><label>编码 {{ sourceB }}</label>
              <select v-model="cfg.encoding_b" :disabled="!cfgEditing"><option>auto</option><option>utf-8</option><option>gbk</option><option>gb18030</option><option>latin-1</option></select></div>
          </div>
          <div class="join-form-box" style="margin-top:10px;" v-if="cfgEditing || cfg.join_enabled">
            <div class="jfb-head">🔗 文本连接对比 · 双向外联补充（差异只高亮，不改行状态）
              <label v-if="cfgEditing" style="margin-left:8px;font-weight:400;"><input type="checkbox" v-model="cfg.join_enabled" />启用关联</label>
            </div>
            <div class="form-grid" v-if="cfgEditing || cfg.join_enabled">
              <div class="field mono"><label>命名规则模板（支持 {key}）</label>
                <input v-model="cfg.join_file_pattern" :readonly="!cfgEditing" placeholder="如 REF_{key}.txt" spellcheck="false" /></div>
              <div class="field mono"><label>取数列（多列 / 分隔）</label>
                <input v-model="cfg.join_fetch_seq" :readonly="!cfgEditing" placeholder="如 2/3" /></div>
              <div class="field"><label>外联内键栏位（可空 = 取首条）</label>
                <input v-model="cfg.join_target_key_seq" :readonly="!cfgEditing" placeholder="如 1" /></div>
              <div class="field"><label>外联目录 A</label>
                <input v-model="cfg.join_dir_a" :readonly="!cfgEditing" placeholder="可空" spellcheck="false" /></div>
              <div class="field"><label>外联目录 B</label>
                <input v-model="cfg.join_dir_b" :readonly="!cfgEditing" placeholder="可空" spellcheck="false" /></div>
              <div class="field"><label>外联分隔符（默认「 | 」）</label>
                <input v-model="cfg.join_delimiter" :readonly="!cfgEditing" placeholder="留空默认  |  " spellcheck="false" /></div>
              <div class="field"><label>外联编码</label>
                <input v-model="cfg.join_encoding" :readonly="!cfgEditing" placeholder="auto" spellcheck="false" /></div>
              <div class="field"><label>外联尾部前缀</label>
                <input v-model="cfg.join_trailer_prefix" :readonly="!cfgEditing" placeholder="留空默认 |||||" spellcheck="false" /></div>
              <div class="field"><label>补充区标签</label>
                <input v-model="cfg.join_label" :readonly="!cfgEditing" placeholder="可空" /></div>
            </div>
          </div>
          <div v-if="cfgErr" class="error-box" style="margin-top:8px;">{{ cfgErr }}</div>
          <p class="hint" style="margin:8px 0 0;">重跑作用于本批次下全部普通文本对比任务（各任务 A/B 来源命名保留）；仅修改单任务请用「普通文本比对」页重新提交。</p>
        </div>
      </div>

      <ReportZone :job-id="jobId" base="textline-jobs" section="line" zone="diff" title="行差异（主键相同、内容不同，逐字符高亮）" tone="diff"
                  :default-open="true" :source-a="sourceA" :source-b="sourceB" :initial-total="s ? s.diff : null" :join="joinMeta" :key="'td' + jobId + '-' + zoneNonce" />
      <ReportZone :job-id="jobId" base="textline-jobs" section="line" zone="unmatched" title="行 · 单侧不匹配（仅一侧有）" tone="unmatched"
                  :default-open="true" :source-a="sourceA" :source-b="sourceB" :initial-total="s ? (s.only_a + s.only_b) : null" :join="joinMeta" :key="'tu' + jobId + '-' + zoneNonce" />
      <ReportZone :job-id="jobId" base="textline-jobs" section="line" zone="equal" title="行 · 完全一致" tone="equal"
                  :default-open="false" :source-a="sourceA" :source-b="sourceB" :initial-total="s ? s.equal : null" :join="joinMeta" :key="'te' + jobId + '-' + zoneNonce" />
    </template>
  </div>
  <div v-else class="loading">加载中…</div>`,
};

/* ---------- 配置管理页：全部文本对比配置（查询/修改/新增/删除）+ 对比配置分组（管理与 Excel 导入） ---------- */
const ConfigManagePage = {
  components: { SeqField, ListPager },
  props: ["encodings"],
  setup(props) {
    // ---- 对比配置 ----
    const cfgQuery = ref(""); const configs = ref([]); const badLines = ref(0);
    const cfgErr = ref(""); const busy = ref(false);
    // 同（昵称+通配名）规则多文件共存清单（需求⑤提示：use_all 生效优先级=来源文件列所列者）
    const dups = ref([]);
    const dupMap = computed(() => {
      const m = {};
      (dups.value || []).forEach(d => { m[d.nickname + "\u0000" + (d.file_glob || "*")] = d.files || []; });
      return m;
    });
    async function loadConfigs() {
      busy.value = true;
      try {
        // 需求⑥：选择配置文件后仅展示该文件内的配置项（source 参数，后端逐文件展平过滤）
        const ps = new URLSearchParams();
        if (cfgQuery.value.trim()) ps.set("q", cfgQuery.value.trim());
        if (selFile.value) ps.set("source", selFile.value);
        const r = await api("/api/configs/manage" + (ps.toString() ? "?" + ps.toString() : ""));
        configs.value = r.configs || []; badLines.value = r.bad_lines || 0;
        dups.value = r.dups || []; cfgErr.value = "";
      } catch (e) { cfgErr.value = e.message; }
      finally { busy.value = false; }
    }
    onMounted(loadConfigs);
    const cfgPg = usePager(() => configs.value, 50);
    watch(cfgQuery, () => { cfgPg.reset(); });

    // ---- 配置文件（需求⑤）：清单（规则数/修改时间/受保护）+ 新建（空白/复制当前）/重命名/删除 ----
    const confFiles = ref([]);
    async function loadConfFiles() {
      try { const r = await api("/api/config-files"); confFiles.value = r.files || []; }
      catch (e) { confFiles.value = []; }
    }
    onMounted(loadConfFiles);
    // 文件管理选中项（下拉选择 + 重命名/删除，千级文件规模友好）
    const selFile = ref("current.conf");
    const selFileInfo = computed(() => confFiles.value.find(f => f.name === selFile.value) || null);
    watch(selFile, () => { cfgPg.reset(); loadConfigs(); }); // 文件切换联动（需求⑥）：仅展示该文件内配置项
    const fileModal = reactive({ open: false, mode: "new", err: "", form: { name: "", from: "blank", orig: "" } });
    // 勘误③：新增配置文件 = 空白 或 从 current.conf 选择单条条目带入其配置（不再复制整个 current.conf）
    const currentRules = ref([]);
    const entryQuery = ref("");
    const entryPick = ref("");
    const entryCfg = ref(null);
    const entryOptions = computed(() => {
      const q = entryQuery.value.trim().toLowerCase();
      const list = !q ? currentRules.value : currentRules.value.filter(c =>
        (c.nickname || "").toLowerCase().indexOf(q) >= 0 || (c.file_glob || "").toLowerCase().indexOf(q) >= 0);
      return list.slice(0, 50);
    });
    function pickEntry(c) { entryPick.value = c.nickname; entryCfg.value = c; }
    function newConfFile() {
      fileModal.mode = "new"; fileModal.err = "";
      Object.assign(fileModal.form, { name: "", from: "blank", orig: "" });
      entryQuery.value = ""; entryPick.value = ""; entryCfg.value = null;
      // 条目选择器数据源 = current.conf 全量规则（source 参数逐文件展平，避免同名规则被独立文件遮蔽漏条目）
      api("/api/configs/manage?source=current.conf").then(r => {
        currentRules.value = r.configs || [];
      }).catch(() => { currentRules.value = []; });
      fileModal.open = true;
    }
    function renameConfFile(f) {
      fileModal.mode = "rename"; fileModal.err = "";
      Object.assign(fileModal.form, { name: f.name.replace(/\.conf$/i, ""), from: "blank", orig: f.name });
      fileModal.open = true;
    }
    // 勘误②：规则编辑弹窗的「另存为」——当前修改后的规则存为新配置文件（只含此条，原文件不动）
    const saveAsModal = reactive({ open: false, err: "", form: { name: "" } });
    function openSaveAs() {
      saveAsModal.err = ""; saveAsModal.form.name = "";
      saveAsModal.open = true;
    }
    async function saveAs() {
      saveAsModal.err = "";
      const name = (saveAsModal.form.name || "").trim();
      if (!name) { saveAsModal.err = "文件名不能为空"; return; }
      try {
        const body = cfgBody();
        delete body.source_file; delete body.source_line; // 另存为：独立新文件，不触发原文件行覆盖
        await jpost("/api/configs", Object.assign(body, { target: name }));
        cfgModal.open = false; saveAsModal.open = false;
        loadConfigs(); loadConfFiles();
        notify("配置「" + cfgModal.form.nickname + "」已另存到 " + name
            + (name.toLowerCase().endsWith(".conf") ? "" : ".conf") + "（原文件不受影响）");
      } catch (e) { saveAsModal.err = "另存失败: " + e.message; }
    }
    async function saveConfFile() {
      fileModal.err = "";
      const name = (fileModal.form.name || "").trim();
      if (!name) { fileModal.err = "文件名不能为空"; return; }
      if (fileModal.mode === "new" && fileModal.form.from === "entry" && !entryCfg.value) {
        fileModal.err = "请选择要带入的 current.conf 条目"; return;
      }
      try {
        if (fileModal.mode === "new") {
          // 勘误③：新文件一律空白创建；选择条目时创建后直接打开预填该条配置的编辑弹框，保存进新文件
          await jpost("/api/config-files", { name, from: "blank" });
          fileModal.open = false;
          loadConfFiles(); loadConfigs();
          if (fileModal.form.from === "entry" && entryCfg.value) {
            prefillFromEntry(entryCfg.value, name);
          } else {
            notify("配置文件已创建：" + name + (name.toLowerCase().endsWith(".conf") ? "" : ".conf"));
          }
        } else {
          const r = await jpost("/api/config-files/rename", { from: fileModal.form.orig, to: name });
          notify("配置文件已重命名：" + r.from + " → " + r.to);
          fileModal.open = false;
          loadConfFiles(); loadConfigs();
        }
      } catch (e) {
        fileModal.err = (fileModal.mode === "new" ? "创建失败: " : "重命名失败: ") + e.message;
      }
    }
    async function deleteConfFile(f) {
      if (f.protected) { notify("current.conf / default.conf 为系统文件，不可删除", "err"); return; }
      const ok = await askConfirm("删除配置文件「" + f.name + "」（" + f.rules + " 条规则）？历史作业不受影响（其记录的是创建时的配置来源）。", { danger: true });
      if (!ok) return;
      try {
        await api("/api/config-files?name=" + encodeURIComponent(f.name), { method: "DELETE" });
        notify("配置文件「" + f.name + "」已删除");
        loadConfFiles(); loadConfigs();
      } catch (e) { notify("删除失败: " + e.message, "err"); }
    }

    // ---- 配置弹框列名提示（主键/跳过序列 ⓘ：列号 → 列名）----
    // 优先级与对比作业注入列名一致：配置自带 COLS → 昵称命中源系统字段配置 → 文件名通配宽匹配。
    // 按需单表查询 + 结果缓存（进行中的请求也复用）：800 表 / 万级栏位规模下不随配置列表全量下发。
    const modalNames = ref([]);        // 当前弹框 0-based 列名
    const modalNamesInfo = ref("");    // 来源说明（弹框内提示）
    let modalOwnCols = null;           // 配置自带 COLS（编辑 / 带入条目时）
    const colNamesCache = {};          // "昵称\0通配名" -> Promise<{report_id, matched_by, names}>
    let namesToken = 0;                // 过期响应丢弃（昵称连续修改 / 弹框切换）
    let namesTimer = null;
    async function loadModalNames() {
      const token = ++namesToken;
      const nick = (cfgModal.form.nickname || "").trim();
      const glob = (cfgModal.form.file_glob || "").trim();
      const own = Array.isArray(modalOwnCols) && modalOwnCols.some(n => n) ? modalOwnCols : null;
      if (own) {
        modalNames.value = own;
        modalNamesInfo.value = "取自配置自带列名 COLS（" + own.length + " 列）";
        return;
      }
      modalNames.value = [];
      // 昵称为空且通配名为纯通配符（* / ?）时无法定位表：不请求
      if (!nick && (!glob || /^[?*]+$/.test(glob))) { modalNamesInfo.value = "填写昵称后自动解析列名"; return; }
      const key = nick + "\u0000" + glob;
      let p = colNamesCache[key];
      if (!p) {
        modalNamesInfo.value = "列名解析中…";
        const ps = new URLSearchParams();
        if (nick) ps.set("nickname", nick);
        if (glob) ps.set("file_glob", glob);
        p = colNamesCache[key] = api("/api/configs/column-names?" + ps.toString());
      }
      let hit;
      try { hit = await p; }
      catch (e) { delete colNamesCache[key]; hit = { names: [], report_id: null, matched_by: null }; } // 失败不缓存：下次重试
      if (token !== namesToken) return; // 昵称/通配名已变或弹框已切换：丢弃过期响应
      const names = hit.names || [];
      modalNames.value = names;
      modalNamesInfo.value = names.length
        ? "取自已导入的源系统字段配置 " + hit.report_id + "（"
          + (hit.matched_by === "file_glob" ? "按文件名通配匹配" : "按昵称匹配") + "，" + names.length + " 列）"
        : "未找到列名映射（配置无 COLS，且昵称 / 文件名通配未命中已导入的源系统字段配置）";
    }
    function watchModalNames() { // 弹框内改昵称/通配名：防抖重新解析
      clearTimeout(namesTimer);
      namesTimer = setTimeout(() => { if (cfgModal.open) loadModalNames(); }, 350);
    }
    const CFG_JOIN_EMPTY = (() => { const o = { join_enabled: false, trim_space: false }; STD_JOIN_FIELDS.forEach(k => { o[k] = ""; }); return o; })();
    function cfgJoinEcho(c) {
      const en = !!(c && c.join_enabled);
      const o = { join_enabled: en, trim_space: !!(c && c.trim_space) };
      STD_JOIN_FIELDS.forEach(k => { o[k] = (en && c[k] != null) ? c[k] : ""; });
      if (en) {
        o.join_delimiter = c.join_delimiter != null ? c.join_delimiter : "";
        o.join_trailer_prefix = c.join_trailer_prefix != null ? c.join_trailer_prefix : "";
      }
      return o;
    }
    const cfgModal = reactive({ open: false, mode: "new", err: "", origin: null,
      form: { nickname: "", file_glob: "*", key_seq: "", omit_seq: "", delimiter: " | ",
              source_a: "A", source_b: "B", pri_seq: "", addmod: "", target: "current.conf",
              cond_groups: [], ...CFG_JOIN_EMPTY } });
    watch(() => [cfgModal.form.nickname, cfgModal.form.file_glob], watchModalNames);
    function newConfig() {
      cfgModal.mode = "new"; cfgModal.err = ""; cfgModal.origin = null;
      Object.assign(cfgModal.form, { nickname: "", file_glob: "*", key_seq: "", omit_seq: "",
        delimiter: " | ", trailer_prefix: "|||||", encoding_a: "auto", encoding_b: "auto",
        source_a: "A", source_b: "B", pri_seq: "", addmod: "", target: "current.conf",
        cond_groups: [], ...CFG_JOIN_EMPTY });
      modalOwnCols = null; loadModalNames();
      cfgModal.open = true;
    }
    // 勘误③：带入 current.conf 已有条目的完整配置 → 编辑后保存进新文件（供同一文本按不同配置对比）
    function prefillFromEntry(e, targetFile) {
      cfgModal.mode = "new"; cfgModal.err = ""; cfgModal.origin = null;
      Object.assign(cfgModal.form, {
        nickname: e.nickname || "", file_glob: e.file_glob || "",
        key_seq: seqToStr(e.key_columns), omit_seq: seqToStr(e.omit_columns),
        delimiter: e.delimiter != null ? e.delimiter : " | ",
        trailer_prefix: e.trailer_prefix || "|||||",
        encoding_a: e.encoding_a || "auto", encoding_b: e.encoding_b || "auto",
        source_a: e.source_a || "A", source_b: e.source_b || "B",
        pri_seq: e.pri_seq || "", addmod: e.addmod || "", target: targetFile,
        cond_groups: condDefsToGroups(e.cond_defs), ...cfgJoinEcho(e) });
      modalOwnCols = e.column_names || null; loadModalNames();
      cfgModal.open = true;
    }
    function editConfig(c) {
      cfgModal.mode = "edit"; cfgModal.err = "";
      // 勘误②：保存写该规则当前所在文件（default.conf 为基线不可写 → 回退 current.conf）；
      // 想另存独立文件用「另存为」按钮，不影响原文件。
      // 需求⑦⑧：记录来源文件+行号——保存按行号精准覆盖原行，删除按行号精准删行
      const tgt = c._source === "default.conf" ? "current.conf" : (c._source || "current.conf");
      cfgModal.origin = (c._source && c.line_no && c._source !== "default.conf")
          ? { file: c._source, line: c.line_no } : null;
      Object.assign(cfgModal.form, {
        nickname: c.nickname || "", file_glob: c.file_glob == null ? "" : c.file_glob,
        key_seq: seqToStr(c.key_columns), omit_seq: seqToStr(c.omit_columns),
        delimiter: c.delimiter != null ? c.delimiter : " | ",
        trailer_prefix: c.trailer_prefix || "|||||",
        encoding_a: c.encoding_a || "auto", encoding_b: c.encoding_b || "auto",
        source_a: c.source_a || "A", source_b: c.source_b || "B",
        pri_seq: c.pri_seq || "", addmod: c.addmod || "", target: tgt,
        cond_groups: condDefsToGroups(c.cond_defs), ...cfgJoinEcho(c) });
      modalOwnCols = c.column_names || null; loadModalNames();
      cfgModal.open = true;
    }
    // 条件对比组编辑：组级增删/上下移 + 组内子规则增删/上下移（顺序 = 路由优先级）
    function addCondGroup() { cfgModal.form.cond_groups.push({ name: "", rules: [newSubRule()] }); }
    function delCondGroup(i) { cfgModal.form.cond_groups.splice(i, 1); }
    function moveCondGroup(i, d) {
      const j = i + d;
      if (j < 0 || j >= cfgModal.form.cond_groups.length) return;
      const arr = cfgModal.form.cond_groups;
      [arr[i], arr[j]] = [arr[j], arr[i]];
    }
    function addSub(g) { g.rules.push(newSubRule()); }
    function delSub(g, i) { if (g.rules.length > 1) g.rules.splice(i, 1); }
    function moveSub(g, i, d) {
      const j = i + d;
      if (j < 0 || j >= g.rules.length) return;
      [g.rules[i], g.rules[j]] = [g.rules[j], g.rules[i]];
    }
    function cfgBody() {
      return {
        nickname: cfgModal.form.nickname, file_glob: cfgModal.form.file_glob, // 空串合法（精准行覆盖键对齐）
        key_seq: cfgModal.form.key_seq || null, omit_seq: cfgModal.form.omit_seq || null,
        delimiter: cfgModal.form.delimiter, trailer_prefix: cfgModal.form.trailer_prefix,
        encoding_a: cfgModal.form.encoding_a, encoding_b: cfgModal.form.encoding_b,
        source_a: cfgModal.form.source_a || null, source_b: cfgModal.form.source_b || null,
        pri_seq: cfgModal.form.pri_seq || null, addmod: cfgModal.form.addmod || null,
        // 条件对比组（显式传，空数组 = 清空）：仅下发含有效子规则的组，rules 数组新形状
        cond_groups: groupsToPayload(cfgModal.form.cond_groups),
        target: cfgModal.form.target || "current.conf",
        // 需求⑦：编辑模式携带来源文件+行号 → 后端按行精准覆盖原行（另存为/新增不带）
        source_file: cfgModal.mode === "edit" && cfgModal.origin ? cfgModal.origin.file : null,
        source_line: cfgModal.mode === "edit" && cfgModal.origin ? cfgModal.origin.line : null,
        ...joinBodyFields(cfgModal.form, STD_JOIN_FIELDS, cfgModal.form.join_enabled),
        trim_space: !!cfgModal.form.trim_space,
      };
    }
    async function saveConfig() {
      cfgModal.err = "";
      if (!cfgModal.form.nickname.trim()) { cfgModal.err = "昵称不能为空"; return; }
      try {
        const r = await jpost("/api/configs", cfgBody());
        cfgModal.open = false; loadConfigs(); loadConfFiles();
        const where = (cfgModal.form.target || "current.conf");
        notify("配置「" + cfgModal.form.nickname + "」已保存到 " + where
            + (r && r.replaced_line ? "（覆盖原第 " + r.replaced_line + " 行，其他配置文件不受影响）"
               : "（新增一行，其他配置文件不受影响）"));
      } catch (e) { cfgModal.err = "保存失败: " + e.message; }
    }
    async function deleteConfig(c) {
      // 需求⑧：列表行自带来源文件+行号 → 精准删该行（不波及其他文件/同名规则）
      const precise = !!(c._source && c.line_no && c._source !== "default.conf");
      const ok = await askConfirm(precise
          ? "删除配置「" + c.nickname + "」？将精准删除 " + c._source + " 第 " + c.line_no
            + " 行的该规则行（其他配置文件及其中同名规则不受影响）。"
          : "删除配置「" + c.nickname + "」？将从全部配置文件移除该昵称的规则行（基线 default.conf 同样清理）。",
          { danger: true });
      if (!ok) return;
      try {
        const qs = new URLSearchParams({ nickname: c.nickname });
        if (precise) { qs.set("source", c._source); qs.set("line_no", String(c.line_no)); }
        await api("/api/configs?" + qs.toString(), { method: "DELETE" });
        notify("配置「" + c.nickname + "」已删除"
            + (precise ? "（" + c._source + " 第 " + c.line_no + " 行）" : ""));
        loadConfigs(); loadConfFiles();
      } catch (e) { notify("删除失败: " + e.message, "err"); }
    }

    // ---- 对比配置分组 ----
    const groups = ref([]); const grpErr = ref(""); const grpBusy = ref(false);
    // 分组成员 ↔ 现有配置昵称对照：未命中的成员标红提示（避免清单写错昵称后批次静默漏文本）
    const configNicks = computed(() => new Set(configs.value.map(c => c.nickname)));
    function missCount(g) { return (g.members || []).filter(m => !configNicks.value.has(m)).length; }
    async function loadGroups() {
      grpBusy.value = true;
      try { const r = await api("/api/compare-groups"); groups.value = r.groups || []; grpErr.value = ""; }
      catch (e) { grpErr.value = e.message; }
      finally { grpBusy.value = false; }
    }
    onMounted(loadGroups);

    const grpModal = reactive({ open: false, mode: "new", err: "", form: { name: "", membersText: "" } });
    function newGroup() {
      grpModal.mode = "new"; grpModal.err = "";
      Object.assign(grpModal.form, { name: "", membersText: "" });
      grpModal.open = true;
    }
    function editGroup(g) {
      grpModal.mode = "edit"; grpModal.err = "";
      Object.assign(grpModal.form, { name: g.name, membersText: (g.members || []).join("、") });
      grpModal.open = true;
    }
    async function saveGroup() {
      grpModal.err = "";
      const members = grpModal.form.membersText.split(/[、,，;；\n\r\t|/]+/)
        .map(s => s.trim()).filter(s => s.length);
      if (!grpModal.form.name.trim()) { grpModal.err = "分组名称不能为空"; return; }
      if (!members.length) { grpModal.err = "至少填写一个文本昵称"; return; }
      try {
        await jpost("/api/compare-groups", { name: grpModal.form.name, members });
        grpModal.open = false; loadGroups();
        notify("分组「" + grpModal.form.name + "」已保存（" + members.length + " 个成员）");
      } catch (e) { grpModal.err = "保存失败: " + e.message; }
    }
    async function deleteGroup(g) {
      const ok = await askConfirm("删除分组「" + g.name + "」（" + g.count + " 个成员）？", { danger: true });
      if (!ok) return;
      try {
        await api("/api/compare-groups?name=" + encodeURIComponent(g.name), { method: "DELETE" });
        notify("分组「" + g.name + "」已删除"); loadGroups();
      } catch (e) { notify("删除失败: " + e.message, "err"); }
    }
    async function importGroups(ev) {
      const f = ev.target.files && ev.target.files[0];
      if (!f) return;
      const fd = new FormData(); fd.append("file", f);
      try {
        const r = await api("/api/compare-groups/import", { method: "POST", body: fd });
        notify("分组导入成功：" + (r.groups || []).join("、") + "（共 " + r.total + " 组）");
        loadGroups();
      } catch (e) { notify("导入失败: " + e.message, "err"); }
      ev.target.value = "";
    }

    // ---- 普通文本比对配置（textline_configs.jsonl 专属存储，需求⑤）----
    const tlConfigs = ref([]); const tlErr = ref(""); const tlBusy = ref(false);
    async function loadTlConfigs() {
      tlBusy.value = true;
      try { tlConfigs.value = (await api("/api/textline-configs")).configs || []; tlErr.value = ""; }
      catch (e) { tlErr.value = e.message; }
      finally { tlBusy.value = false; }
    }
    onMounted(loadTlConfigs);
    const tlModal = reactive({ open: false, mode: "new", err: "",
      form: { nickname: "", group_name: "", file_regex: "", key_positions: "",
              encoding_a: "auto", encoding_b: "auto", source_a: "", source_b: "", join_enabled: false } });
    COMMON_JOIN_FIELDS.forEach(k => { tlModal.form[k] = ""; });
    function newTlConfig() {
      tlModal.mode = "new"; tlModal.err = "";
      Object.assign(tlModal.form, { nickname: "", group_name: "", file_regex: "", key_positions: "",
        encoding_a: "auto", encoding_b: "auto", source_a: "", source_b: "", join_enabled: false });
      fillJoinForm(tlModal.form, COMMON_JOIN_FIELDS, null, false);
      tlModal.open = true;
    }
    function editTlConfig(c) {
      tlModal.mode = "edit"; tlModal.err = "";
      Object.assign(tlModal.form, { nickname: c.nickname || "", group_name: c.group_name || "",
        file_regex: c.file_regex || "", key_positions: c.key_positions || "",
        encoding_a: c.encoding_a || "auto", encoding_b: c.encoding_b || "auto",
        source_a: c.source_a || "", source_b: c.source_b || "" });
      const j = c.join || null;
      const en = !!(j && (j.file_pattern || j.filePattern));
      tlModal.form.join_enabled = en;
      if (j && en) {
        tlModal.form.join_file_pattern = j.file_pattern || j.filePattern || "";
        tlModal.form.join_fetch_seq = seqFromCols(j.fetch_columns || j.fetchColumns);
        tlModal.form.join_target_key_seq = seqFromCols(j.target_key_columns || j.targetKeyColumns);
        tlModal.form.join_dir_a = j.dir_a || j.dirA || "";
        tlModal.form.join_dir_b = j.dir_b || j.dirB || "";
        tlModal.form.join_label = j.label || "";
        tlModal.form.join_delimiter = j.delimiter || "";
        tlModal.form.join_encoding = j.encoding || "";
        tlModal.form.join_trailer_prefix = j.trailer_prefix || j.trailerPrefix || "";
      } else fillJoinForm(tlModal.form, COMMON_JOIN_FIELDS, null, false);
      tlModal.open = true;
    }
    async function saveTlConfig() {
      tlModal.err = "";
      if (!tlModal.form.nickname.trim()) { tlModal.err = "昵称不能为空"; return; }
      try {
        const body = Object.assign({}, tlModal.form, joinBodyFields(tlModal.form, COMMON_JOIN_FIELDS));
        delete body.join_enabled;
        await jpost("/api/textline-configs", body);
        tlModal.open = false; loadTlConfigs();
        notify("普通文本比对配置「" + tlModal.form.nickname + "」已保存");
      } catch (e) { tlModal.err = "保存失败: " + e.message; }
    }
    async function deleteTlConfig(c) {
      const ok = await askConfirm("删除普通文本比对配置「" + c.nickname + "」？", { danger: true });
      if (!ok) return;
      try {
        await api("/api/textline-configs?nickname=" + encodeURIComponent(c.nickname), { method: "DELETE" });
        notify("配置「" + c.nickname + "」已删除"); loadTlConfigs();
      } catch (e) { notify("删除失败: " + e.message, "err"); }
    }

    // ---- 自定义格式对比命名配置（独立存储 custom_format_configs.jsonl；含 join 配置）----
    const cfConfigs = ref([]); const cfErr = ref(""); const cfBusy = ref(false);
    async function loadCfConfigs() {
      cfBusy.value = true;
      try { cfConfigs.value = (await api("/api/custom-configs")).configs || []; cfErr.value = ""; }
      catch (e) { cfErr.value = e.message; }
      finally { cfBusy.value = false; }
    }
    onMounted(loadCfConfigs);
    const CF_JOIN_KEYS = CUSTOM_JOIN_FIELDS;
    function cfEmptyJoin() {
      const o = { join_enabled: false };
      CF_JOIN_KEYS.forEach(k => { o[k] = ""; });
      return o;
    }
    function cfJoinEcho(c) {
      const o = cfEmptyJoin();
      if (c && c.join_enabled) {
        o.join_enabled = true;
        CF_JOIN_KEYS.forEach(k => { o[k] = c[k] != null ? c[k] : ""; });
      }
      return o;
    }
    const cfModal = reactive({ open: false, mode: "new", err: "",
      form: { nickname: "", start_pattern: "^\\{1:", end_pattern: "^-\\}", key_pattern: ":20:(\\S+)",
              scene_sort: "", source_a: "", source_b: "", label: "", ...cfEmptyJoin() } });
    function newCfConfig() {
      cfModal.mode = "new"; cfModal.err = "";
      Object.assign(cfModal.form, { nickname: "", start_pattern: "^\\{1:", end_pattern: "^-\\}",
        key_pattern: ":20:(\\S+)", scene_sort: "", source_a: "", source_b: "", label: "", ...cfEmptyJoin() });
      cfModal.open = true;
    }
    function editCfConfig(c) {
      cfModal.mode = "edit"; cfModal.err = "";
      Object.assign(cfModal.form, {
        nickname: c.nickname || "", start_pattern: c.start_pattern || "", end_pattern: c.end_pattern || "",
        key_pattern: c.key_pattern || "", scene_sort: c.scene_sort || "", source_a: c.source_a || "",
        source_b: c.source_b || "", label: c.label || "", ...cfJoinEcho(c) });
      cfModal.open = true;
    }
    function cfBody() {
      const f = cfModal.form;
      const en = !!f.join_enabled;
      const body = { nickname: f.nickname, start_pattern: f.start_pattern,
        end_pattern: f.end_pattern, key_pattern: f.key_pattern, scene_sort: f.scene_sort,
        source_a: f.source_a, source_b: f.source_b, label: f.label };
      CF_JOIN_KEYS.forEach(k => { body[k] = en ? (f[k] || "") : ""; });
      return body;
    }
    async function saveCfConfig() {
      cfModal.err = "";
      if (!cfModal.form.nickname.trim()) { cfModal.err = "配置名称不能为空"; return; }
      if (!String(cfModal.form.start_pattern || "").trim()) { cfModal.err = "段起始匹配式不能为空"; return; }
      try {
        await jpost("/api/custom-configs", cfBody());
        cfModal.open = false; loadCfConfigs();
        notify("自定义格式配置「" + cfModal.form.nickname.trim() + "」已保存");
      } catch (e) { cfModal.err = "保存失败: " + e.message; }
    }
    async function deleteCfConfig(c) {
      const ok = await askConfirm("删除自定义格式配置「" + c.nickname + "」？", { danger: true });
      if (!ok) return;
      try {
        await api("/api/custom-configs?nickname=" + encodeURIComponent(c.nickname), { method: "DELETE" });
        notify("已删除配置「" + c.nickname + "」"); loadCfConfigs();
      } catch (e) { notify("删除失败: " + e.message, "err"); }
    }
    async function importCfConfigs(ev) {
      const f = ev.target.files && ev.target.files[0];
      if (!f) return;
      try {
        const text = await f.text();
        let data;
        try { data = JSON.parse(text); } catch (e) { throw new Error("JSON 解析失败: " + e.message); }
        const r = await jpost("/api/custom-configs/import", Array.isArray(data) ? { configs: data } : data);
        notify("自定义格式配置导入成功：导入 " + r.imported + " 条（共 " + r.total + " 条）");
        loadCfConfigs();
      } catch (e) { notify("导入失败: " + e.message, "err"); }
      ev.target.value = "";
    }

    function cfMt950() {
      cfModal.form.start_pattern = "^\\{1:"; cfModal.form.end_pattern = "^-\\}";
      cfModal.form.key_pattern = ":20:(\\S+)";
    }

    return { cfgQuery, configs, badLines, cfgErr, busy, loadConfigs, cfgPg, dups, dupMap,
             cfgLock,
             cfConfigs, cfErr, cfBusy, loadCfConfigs, cfModal, newCfConfig, editCfConfig, cfMt950,
             saveCfConfig, deleteCfConfig, importCfConfigs,
             confFiles, selFile, selFileInfo,
             fileModal, newConfFile, renameConfFile, saveConfFile, deleteConfFile, loadConfFiles,
             entryQuery, entryPick, entryOptions, pickEntry,
             saveAsModal, openSaveAs, saveAs,
             cfgModal, newConfig, editConfig, saveConfig, deleteConfig, configNicks, missCount,
             modalNames, modalNamesInfo,
             addCondGroup, delCondGroup, moveCondGroup, addSub, delSub, moveSub,
             groups, grpErr, grpBusy, loadGroups, grpModal, newGroup, editGroup, saveGroup,
             deleteGroup, importGroups, fmtTime,
             tlConfigs, tlErr, tlBusy, loadTlConfigs,
             tlModal, newTlConfig, editTlConfig, saveTlConfig, deleteTlConfig };
  },
  template: `
  <div>
    <PageHeader title="配置管理" sub="全部文本对比配置的查询 / 修改 / 新增 / 删除；对比配置分组用于目录对比时圈定对比范围（分组可 Excel 导入）" />
    <!-- 🔒 锁闭只读标识：修改/新增/删除按钮置灰（后台 423 强校验兜底） -->
    <div class="card ro-banner" v-if="cfgLock.locked">
      <div class="card-body ro-banner-row">
        🔒 配置已锁闭：本页面为<b>只读</b>——查询、刷新可用；修改 / 新增 / 删除 / 导入已置灰，
        如需变更请先到「设置」页解除锁闭（修改保存会被后台拒绝，不会持久化）。
      </div>
    </div>
    <div class="card">
      <div class="card-head">⚙️ 对比配置（{{ configs.length }} 条<template v-if="badLines"> · {{ badLines }} 行坏行已跳过</template>）
        <div class="head-actions">
          <ListPager :page="cfgPg.page" :pages="cfgPg.pages" :total="cfgPg.total" :size="cfgPg.size"
                     @go="cfgPg.go" @resize="cfgPg.resize" />
          <button class="mini-btn" @click="loadConfigs" :disabled="busy">↻ 刷新</button>
          <button class="mini-btn" @click="newConfig" :disabled="cfgLock.locked"
                  title="配置已锁闭：新增不可用">＋ 新增配置</button>
          <button class="mini-btn" @click="newConfFile" :disabled="cfgLock.locked"
                  title="新建独立配置文件（空白或从 current.conf 选条目带入配置作起点），供同一文本按不同配置对比；配置已锁闭时不可用">🗂 新增配置文件</button>
        </div>
      </div>
      <div class="card-body">
        <div class="conf-file-bar" v-if="confFiles.length">
          <b>🗂 配置文件：</b>
          <select v-model="selFile" class="styled-select" style="min-width:200px;">
            <option value="">全部配置（{{ confFiles.reduce((n, f) => n + (f.rules || 0), 0) }} 条）</option>
            <option v-for="f in confFiles" :key="f.name" :value="f.name"
                    :disabled="f.name === 'default.conf'">{{ f.name }}（{{ f.rules || 0 }} 条）</option>
          </select>
          <template v-if="selFileInfo">
            <span class="hint">{{ selFileInfo.rules || 0 }} 条规则 · 修改于 {{ selFileInfo.mtime ? fmtTime(selFileInfo.mtime) : '—' }}<template v-if="selFileInfo.protected"> · 🔒 系统文件</template></span>
            <button v-if="!selFileInfo.protected" class="mini-btn" @click="renameConfFile(selFileInfo)" :disabled="cfgLock.locked">✏️ 重命名</button>
            <button v-if="!selFileInfo.protected" class="mini-btn" @click="deleteConfFile(selFileInfo)" :disabled="cfgLock.locked">🗑 删除文件</button>
          </template>
          <span class="hint" style="margin-left:8px;">修改保存写入规则所在文件，「另存为」可存为新文件；新增配置默认写入 current.conf。</span>
        </div>
        <div class="sec-search">
          <label>搜索 <input v-model="cfgQuery" @input="loadConfigs" placeholder="按昵称 / 通配名搜索" style="width:260px;" /></label>
        </div>
        <div class="error-box" v-if="cfgErr">{{ cfgErr }}</div>
        <div class="empty" v-if="!configs.length">无配置（可在「新建对比」页保存，或点右上「新增配置」）</div>
        <div v-else style="overflow-x:auto;">
          <table class="discard-table">
            <thead><tr><th>昵称</th><th>文件名通配</th><th>主键栏位</th><th>跳过栏位</th><th>分隔符</th>
              <th>编码A/B</th><th>优先级</th><th>增量</th><th>关联补充</th><th>来源文件</th><th style="width:130px;">操作</th></tr></thead>
            <tbody>
              <tr v-for="(c, i) in cfgPg.paged" :key="c.nickname + '-' + c._source + '-' + c.line_no">
                <td><b>{{ c.nickname }}</b></td>
                <td class="mono">{{ c.file_glob }}</td>
                <td>{{ c.key_seq || '—' }}</td>
                <td>{{ c.omit_seq || '—' }}</td>
                <td class="mono">{{ c.delimiter }}</td>
                <td>{{ c.encoding_a }} / {{ c.encoding_b }}</td>
                <td>{{ c.pri_seq || '5' }}</td>
                <td>{{ c.addmod || '—' }}</td>
                <td :title="c.join_enabled ? ('命名规则：' + c.join_file_pattern + '；取数列：' + (c.join_fetch_seq || '—')) : ''">
                  <template v-if="c.join_enabled">🔗 {{ c.join_label || c.join_file_pattern }}</template>
                  <template v-else>—</template>
                  <span v-if="c.trim_space" class="tag cond-badge" style="margin-left:4px;" title="去空格前处理已开启">去空格</span>
                </td>
                <td class="mono">{{ c._source }}<template v-if="c.line_no">:{{ c.line_no }}</template>
                  <span v-if="dupMap[c.nickname + '\u0000' + (c.file_glob || '*')]" class="miss-hint"
                        :title="'同（昵称+通配名）规则还存在于：' + dupMap[c.nickname + '\u0000' + (c.file_glob || '*')].filter(f => f !== c._source).join('、') + '。目录批次「全部配置」按来源文件优先级取本条生效'">⚠ 同名多文件</span></td>
                <td>
                  <button class="mini-btn" @click="editConfig(c)" :disabled="cfgLock.locked"
                          :title="cfgLock.locked ? '配置已锁闭：修改不可用（只读）' : '修改该规则'">✏️ 修改</button>
                  <button class="mini-btn" @click="deleteConfig(c)" :disabled="cfgLock.locked"
                          :title="cfgLock.locked ? '配置已锁闭：删除不可用（只读）' : '删除该规则'">🗑 删除</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="hint" style="margin:8px 0 0;">修改规则「保存」写入其所在文件（弹框中显示目标），「另存为」另立新文件（只含该条、原文件不动）；新增配置默认写入 current.conf；目录批次「全部配置」按来源文件优先级（单配置文件 → current.conf → default.conf）取同名规则生效。</p>
      </div>
    </div>

    <div class="card">
      <div class="card-head">🏷 对比配置分组（{{ groups.length }} 组）
        <div class="head-actions">
          <label class="mini-btn" title="导入 Excel（分组名称 + 文本昵称 两列，同名分组合并替换）" :class="{ 'btn-disabled': cfgLock.locked }" :disabled="cfgLock.locked">📥 导入 Excel<input type="file" accept=".xlsx" style="display:none;" @change="importGroups" :disabled="cfgLock.locked" /></label>
          <button class="mini-btn" @click="loadGroups" :disabled="grpBusy">↻ 刷新</button>
          <button class="mini-btn" @click="newGroup" :disabled="cfgLock.locked">＋ 新增分组</button>
        </div>
      </div>
      <div class="card-body">
        <div class="error-box" v-if="grpErr">{{ grpErr }}</div>
        <div class="empty" v-if="!groups.length">尚无分组。目录对比不选分组 = 对比目录下全部文本；选定分组 = 仅对比分组成员（配置昵称）命中的文本。</div>
        <div v-else style="overflow-x:auto;">
          <table class="discard-table">
            <thead><tr><th>分组名称</th><th>成员数</th><th>成员（配置昵称）</th><th>来源</th><th>导入时间</th><th style="width:130px;">操作</th></tr></thead>
            <tbody>
              <tr v-for="g in groups" :key="g.name">
                <td><b>{{ g.name }}</b></td>
                <td>{{ g.count }}<span v-if="missCount(g)" class="miss-hint" :title="'其中 ' + missCount(g) + ' 个昵称未命中现有对比配置（目录对比时将被跳过）'"> ⚠{{ missCount(g) }} 未命中</span></td>
                <td class="vals"><template v-for="(m, mi) in g.members" :key="m"><span v-if="mi">、</span><span :class="{ miss: !configNicks.has(m) }" :title="configNicks.has(m) ? '' : '未命中现有对比配置（目录对比时该文本将被跳过）'">{{ m }}</span></template></td>
                <td>{{ g.source_file || '—' }}</td>
                <td>{{ g.imported_at ? fmtTime(g.imported_at) : '—' }}</td>
                <td>
                  <button class="mini-btn" @click="editGroup(g)" :disabled="cfgLock.locked"
                          :title="cfgLock.locked ? '配置已锁闭：修改不可用（只读）' : '修改该分组'">✏️ 修改</button>
                  <button class="mini-btn" @click="deleteGroup(g)" :disabled="cfgLock.locked"
                          :title="cfgLock.locked ? '配置已锁闭：删除不可用（只读）' : '删除该分组'">🗑 删除</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="hint" style="margin:8px 0 0;">e.g. 分组「日常对比配置」成员 INXH、INVM、INVM_FACC：目录对比选定该分组后，仅这三类文本读取对比，名单外文本不操作。</p>
      </div>
    </div>

    <div class="card">
      <div class="card-head">📄 普通文本比对配置（{{ tlConfigs.length }} 条 · 独立存储 textline_configs.jsonl）
        <div class="head-actions">
          <button class="mini-btn" @click="loadTlConfigs" :disabled="tlBusy">↻ 刷新</button>
          <button class="mini-btn" @click="newTlConfig" :disabled="cfgLock.locked">＋ 新增配置</button>
        </div>
      </div>
      <div class="card-body">
        <div class="error-box" v-if="tlErr">{{ tlErr }}</div>
        <div class="empty" v-if="!tlConfigs.length">尚无普通文本比对配置。可在「普通文本比对」页签提交时保存，或在此新增；配置组 = 多条配置按文件名正则圈定各自文本，提交页选组即整组核对。</div>
        <div v-else style="overflow-x:auto;">
          <table class="discard-table">
            <thead><tr><th>昵称</th><th>配置组</th><th>文件名正则</th><th>主键区间</th><th>编码A/B</th>
              <th>来源A/B</th><th>保存时间</th><th style="width:130px;">操作</th></tr></thead>
            <tbody>
              <tr v-for="c in tlConfigs" :key="c.nickname">
                <td><b>{{ c.nickname }}</b></td>
                <td>{{ c.group_name || '—' }}</td>
                <td class="mono">{{ c.file_regex || '（全部）' }}</td>
                <td class="mono">{{ c.key_positions || '整行' }}</td>
                <td>{{ c.encoding_a }} / {{ c.encoding_b }}</td>
                <td>{{ c.source_a || 'A' }} / {{ c.source_b || 'B' }}</td>
                <td>{{ c.created_at ? fmtTime(c.created_at) : '—' }}</td>
                <td>
                  <button class="mini-btn" @click="editTlConfig(c)" :disabled="cfgLock.locked"
                          :title="cfgLock.locked ? '配置已锁闭：修改不可用（只读）' : '修改该命名配置'">✏️ 修改</button>
                  <button class="mini-btn" @click="deleteTlConfig(c)" :disabled="cfgLock.locked"
                          :title="cfgLock.locked ? '配置已锁闭：删除不可用（只读）' : '删除该命名配置'">🗑 删除</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="hint" style="margin:8px 0 0;">普通文本比对 = 每行按字符位置区间提取主键、整行逐字核对；同组内按落库顺序求值（首条正则命中的配置生效）；导入/导出入口在「设置」页。</p>
      </div>
    </div>

    <div class="card">
      <div class="card-head">🧩 自定义格式对比配置（{{ cfConfigs.length }} 条 · 独立存储 custom_format_configs.jsonl）
        <div class="head-actions">
          <a class="mini-btn" href="/api/custom-configs/export" download title="导出全部自定义格式配置 JSON">⬇ 导出 JSON</a>
          <label class="mini-btn" title="导入自定义格式配置 JSON（同名覆盖）" :class="{ 'btn-disabled': cfgLock.locked }" :disabled="cfgLock.locked">📥 导入 JSON<input type="file" accept=".json" style="display:none;" @change="importCfConfigs" :disabled="cfgLock.locked" /></label>
          <button class="mini-btn" @click="loadCfConfigs" :disabled="cfBusy">↻ 刷新</button>
          <button class="mini-btn" @click="newCfConfig" :disabled="cfgLock.locked">＋ 新增配置</button>
        </div>
      </div>
      <div class="card-body">
        <div class="error-box" v-if="cfErr">{{ cfErr }}</div>
        <div class="empty" v-if="!cfConfigs.length">尚无自定义格式对比配置。可在「自定义格式对比」页提交时填写配置名称保存，或在此新增。</div>
        <div v-else style="overflow-x:auto;">
          <table class="discard-table">
            <thead><tr><th>配置名称</th><th>段起始匹配式</th><th>段结束匹配式</th><th>主键提取式</th><th>场次排序</th><th>关联补充</th><th>保存时间</th><th style="width:130px;">操作</th></tr></thead>
            <tbody>
              <tr v-for="c in cfConfigs" :key="c.nickname">
                <td><b>{{ c.nickname }}</b></td>
                <td class="mono">{{ c.start_pattern }}</td>
                <td class="mono">{{ c.end_pattern || '—' }}</td>
                <td class="mono">{{ c.key_pattern || '—' }}</td>
                <td class="mono">{{ c.scene_sort || '—' }}</td>
                <td><template v-if="c.join_enabled">🔗 {{ c.join_label || c.join_file_pattern }}<span v-if="c.join_fetch_seq"> · 取数 {{ c.join_fetch_seq }}</span></template><template v-else>—</template><span v-if="c.trim_space"> · 去空格</span></td>
                <td>{{ c.updated_at ? fmtTime(c.updated_at) : '—' }}</td>
                <td>
                  <button class="mini-btn" @click="editCfConfig(c)" :disabled="cfgLock.locked"
                          :title="cfgLock.locked ? '配置已锁闭：修改不可用（只读）' : '修改该命名配置'">✏️ 修改</button>
                  <button class="mini-btn" @click="deleteCfConfig(c)" :disabled="cfgLock.locked"
                          :title="cfgLock.locked ? '配置已锁闭：删除不可用（只读）' : '删除该命名配置'">🗑 删除</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="hint" style="margin:8px 0 0;">自定义格式对比（非传统结构化文本，如 MT950 报文）的命名配置：段起止/主键/场次排序/关联补充取数；在「自定义格式对比」页提交时可选择配置名称引用。</p>
      </div>
    </div>

    <!-- 配置 新增/修改 弹框 -->
    <div class="modal-mask" v-if="cfgModal.open" @click.self="cfgModal.open=false">
      <div class="modal">
        <div class="modal-head">{{ cfgModal.mode === 'new' ? '新增对比配置' : '修改对比配置「' + cfgModal.form.nickname + '」' }}
          <button class="modal-x" @click="cfgModal.open=false">✕</button></div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field"><label>昵称{{ cfgModal.mode === 'edit' ? '（修改=另存新配置，昵称不可改）' : '' }}</label>
              <input v-model="cfgModal.form.nickname" :disabled="cfgModal.mode==='edit'" /></div>
            <div class="field mono"><label>文件名通配</label><input v-model="cfgModal.form.file_glob" /></div>
            <SeqField label="主键序列 KEYSEQ (1-based，留空 = 整行对比)" v-model="cfgModal.form.key_seq" :column-names="modalNames" placeholder="如 3/4/5" />
            <SeqField label="跳过序列 OMITSEQ" v-model="cfgModal.form.omit_seq" :column-names="modalNames" placeholder="如 1/2/10" />
            <div class="field mono"><label>分隔符</label><input v-model="cfgModal.form.delimiter" /></div>
            <div class="field mono"><label>尾部前缀</label><input v-model="cfgModal.form.trailer_prefix" /></div>
            <div class="field"><label>A 编码</label>
              <select v-model="cfgModal.form.encoding_a"><option v-for="e in encodings" :key="e" :value="e">{{ e }}</option></select></div>
            <div class="field"><label>B 编码</label>
              <select v-model="cfgModal.form.encoding_b"><option v-for="e in encodings" :key="e" :value="e">{{ e }}</option></select></div>
            <div class="field"><label>来源A名称（结果页/导出的 A 侧命名）</label><input v-model="cfgModal.form.source_a" /></div>
            <div class="field"><label>来源B名称（结果页/导出的 B 侧命名）</label><input v-model="cfgModal.form.source_b" /></div>
            <div class="field"><label>对比优先级 PRISEQ</label>
              <select v-model="cfgModal.form.pri_seq">
                <option value="">默认（5）</option>
                <option v-for="n in [1,2,3,4,5]" :key="n" :value="String(n)">{{ n }}</option>
              </select></div>
            <div class="field mono"><label>增量过滤 ADDMOD（栏位，逗号分隔）</label>
              <input v-model="cfgModal.form.addmod" placeholder="留空 = 全量" /></div>
            <div class="field" v-if="cfgModal.mode === 'new'"><label>保存目标配置文件（只写所选文件，其他文件不受影响）</label>
              <select v-model="cfgModal.form.target">
                <option v-for="f in confFiles" :key="f.name" :value="f.name"
                        :disabled="f.name === 'default.conf'">{{ f.name }}（{{ f.rules || 0 }} 条）</option>
              </select></div>
            <div class="field" v-else><label>保存目标（写入规则所在文件，其他文件不受影响）</label>
              <input :value="cfgModal.form.target" disabled /></div>
          </div>
          <p class="hint" style="margin:6px 0 0;">ⓘ 列名提示（悬停主键 / 跳过序列旁的 ⓘ）：{{ modalNamesInfo }}</p>
          <div class="join-form-box" style="margin-top:12px;">
            <div class="jfb-head" style="margin-bottom:6px;">
              <label style="display:inline-flex;align-items:center;gap:6px;font-weight:400;">
                <input type="checkbox" v-model="cfgModal.form.trim_space" />去空格前处理（默认关）
              </label>
              <span class="hint">开启后比对与建键前去除栏位首尾空格，界面与导出仍展示原值</span>
            </div>
            <div class="jfb-head">🔗 文本连接对比 · 双向外联补充（可选）
              <label style="display:inline-flex;align-items:center;gap:6px;margin-left:10px;font-weight:400;">
                <input type="checkbox" v-model="cfgModal.form.join_enabled" />启用关联
              </label>
              <span class="hint">A、B 各自目录 + 命名规则链接外联文本，补充栏位原生追加在原文之后；外联差异只高亮不计入差异结论</span>
            </div>
            <div class="form-grid" v-if="cfgModal.form.join_enabled">
              <div class="field mono"><label>关联键栏位（1-based；留空 = 默认主键）</label><input v-model="cfgModal.form.join_key_seq" placeholder="留空用主键，如 1" /></div>
              <div class="field mono"><label>外联内键栏位（1-based；留空 = 不按内键过滤直接取首条）</label><input v-model="cfgModal.form.join_target_key_seq" placeholder="如 1" /></div>
              <div class="field mono"><label>取数列（1-based，多列 / 分隔）</label><input v-model="cfgModal.form.join_fetch_seq" placeholder="如 4/5" /></div>
              <div class="field mono"><label>命名规则模板（支持 {key}、* ? 通配、真 gzip 解压）</label><input v-model="cfgModal.form.join_file_pattern" placeholder="如 EXT_{key}.txt" spellcheck="false" /></div>
              <div class="field"><label>外联目录 A（留空 = A 源文件所在目录）</label><input v-model="cfgModal.form.join_dir_a" placeholder="可空" spellcheck="false" /></div>
              <div class="field"><label>外联目录 B（留空 = B 源文件所在目录）</label><input v-model="cfgModal.form.join_dir_b" placeholder="可空" spellcheck="false" /></div>
              <div class="field"><label>补充区标签（可空）</label><input v-model="cfgModal.form.join_label" placeholder="如 客户信息" /></div>
              <div class="field mono"><label>外联分隔符（留空默认源分隔符）</label><input v-model="cfgModal.form.join_delimiter" placeholder="留空默认源分隔符" /></div>
              <div class="field"><label>外联编码（留空 = auto）</label><input v-model="cfgModal.form.join_encoding" placeholder="auto" /></div>
              <div class="field mono"><label>外联尾部前缀（留空默认 |||||）</label><input v-model="cfgModal.form.join_trailer_prefix" placeholder="留空默认 |||||" /></div>
            </div>
          </div>
          <!-- 条件对比组（[] 段）：行按条件首中路由；组内子规则（条件 → KEY/OMIT/IGN 覆盖顶层令牌）顺序首中生效；未命中走顶层默认规则 -->
          <div class="cond-groups-editor">
            <div class="cge-head"><b>条件对比组</b>
              <button class="mini-btn" @click="addCondGroup">＋ 添加条件组</button>
              <span class="hint" style="margin-left:8px;">组间按顺序首中生效；组内子规则按顺序首中生效；子规则 KEY/OMIT/IGN 留空 = 继承上方顶层令牌；未命中任何条件的行走顶层默认规则</span>
            </div>
            <div class="cge-group" v-for="(g, gi) in cfgModal.form.cond_groups" :key="gi">
              <div class="cge-row">
                <span class="cge-badge">{{ 'COND' + (gi + 1) }}</span>
                <input class="cge-name" v-model="g.name" placeholder="组名（可空）" />
                <button class="mini-btn" @click="moveCondGroup(gi, -1)" :disabled="gi === 0">↑</button>
                <button class="mini-btn" @click="moveCondGroup(gi, 1)" :disabled="gi === cfgModal.form.cond_groups.length - 1">↓</button>
                <button class="mini-btn danger" @click="delCondGroup(gi)">删除</button>
              </div>
              <div class="cge-sub" v-for="(s, si) in g.rules" :key="si">
                <span class="cge-sub-label">条件</span>
                <input class="cge-cond mono" v-model="s.cond" placeholder="条件，如 5<3 或 5=1/2/3,7=A*（多字段逗号分隔）" />
                <input class="cge-seq mono" v-model="s.key_seq" placeholder="KEY 如 3/5/7" />
                <input class="cge-seq mono" v-model="s.omit_seq" placeholder="OMIT" />
                <input class="cge-seq mono" v-model="s.ignore_seq" placeholder="IGN" />
                <button class="mini-btn" @click="moveSub(g, si, -1)" :disabled="si === 0">↑</button>
                <button class="mini-btn" @click="moveSub(g, si, 1)" :disabled="si === g.rules.length - 1">↓</button>
                <button class="mini-btn danger" @click="delSub(g, si)" :disabled="g.rules.length <= 1">删除</button>
              </div>
              <div style="margin-top:4px;">
                <button class="mini-btn" @click="addSub(g)">＋ 添加子规则</button>
              </div>
            </div>
            <p class="hint" v-if="!cfgModal.form.cond_groups.length" style="margin:4px 0 0;">
              未配置条件组 = 全部行走上方顶层规则（与现有行为一致）。</p>
          </div>
          <p class="hint" style="margin:10px 0 0;">保存写入规则所在的目标配置文件（目标内同昵称+通配名规则替换、否则追加，其他文件不受影响）；不想改动原文件时点「另存为」存为新配置文件；已有替换规则与列名映射保留。</p>
          <div class="error-box" v-if="cfgModal.err">{{ cfgModal.err }}</div>
        </div>
        <div class="modal-foot">
          <button class="btn ghost" @click="cfgModal.open=false">取消</button>
          <button class="btn ghost" v-if="cfgModal.mode === 'edit'" @click="openSaveAs"
                  title="把当前修改后的规则另存为一个新配置文件（只含此条，原文件不动）">另存为…</button>
          <button class="btn primary" @click="saveConfig">保存</button>
        </div>
      </div>
    </div>

    <!-- 另存为新配置文件 弹框（勘误②） -->
    <div class="modal-mask" v-if="saveAsModal.open" @click.self="saveAsModal.open=false">
      <div class="modal modal-sm">
        <div class="modal-head">另存为新配置文件
          <button class="modal-x" @click="saveAsModal.open=false">✕</button></div>
        <div class="modal-body">
          <p class="hint">把当前修改后的「{{ cfgModal.form.nickname }}」规则保存为新配置文件（新文件只含此条规则，原文件不受影响）。</p>
          <div class="field" style="margin-top:10px;"><label>新文件名（自动补 .conf 后缀）</label>
            <input v-model="saveAsModal.form.name" placeholder="如 DPTM_BATCH" @keyup.enter="saveAs" /></div>
          <div class="error-box" v-if="saveAsModal.err">{{ saveAsModal.err }}</div>
        </div>
        <div class="modal-foot">
          <button class="btn ghost" @click="saveAsModal.open=false">取消</button>
          <button class="btn primary" @click="saveAs">另存为</button>
        </div>
      </div>
    </div>

    <!-- 配置文件 新建/重命名 弹框（需求⑤） -->
    <div class="modal-mask" v-if="fileModal.open" @click.self="fileModal.open=false">
      <div class="modal modal-sm">
        <div class="modal-head">{{ fileModal.mode === 'new' ? '🗂 新增配置文件' : '🗂 重命名配置文件「' + fileModal.form.orig + '」' }}
          <button class="modal-x" @click="fileModal.open=false">✕</button></div>
        <div class="modal-body">
          <div class="field"><label>文件名（自动补 .conf 后缀）</label>
            <input v-model="fileModal.form.name" placeholder="如 DPTM_BATCH" /></div>
          <div class="field" v-if="fileModal.mode === 'new'"><label>起始内容</label>
            <select v-model="fileModal.form.from">
              <option value="blank">空白配置</option>
              <option value="entry">选择 current.conf 条目带入其配置</option>
            </select></div>
          <div class="field entry-picker" v-if="fileModal.mode === 'new' && fileModal.form.from === 'entry'">
            <label>选择条目（输入昵称 / 通配名过滤）</label>
            <input v-model="entryQuery" @input="entryPick = ''" placeholder="如 AARH 或 01A" />
            <div class="entry-list" v-if="!entryPick">
              <div v-for="e in entryOptions" :key="e.nickname + '\u0000' + (e.file_glob || '')"
                   class="entry-item" @click="pickEntry(e)">
                <b>{{ e.nickname }}</b> <span class="mono">{{ e.file_glob }}</span>
                <span class="hint">{{ e.key_seq || '整行对比' }}</span>
              </div>
              <div v-if="!entryOptions.length" class="hint" style="padding:6px 10px;">无匹配条目</div>
            </div>
            <div v-else class="hint" style="color:var(--eq-bar);">✓ 已选 {{ entryPick }}——创建后进入该条编辑，可修改后保存进新文件</div>
          </div>
          <p class="hint" style="margin:10px 0 0;">current.conf / default.conf 为系统文件（🔒），不可重命名或删除；独立配置文件供同一文本按不同配置对比（提交时选为对比配置文件，或在规则编辑弹框中选为保存目标）。</p>
          <div class="error-box" v-if="fileModal.err">{{ fileModal.err }}</div>
        </div>
        <div class="modal-foot">
          <button class="btn ghost" @click="fileModal.open=false">取消</button>
          <button class="btn primary" @click="saveConfFile">{{ fileModal.mode === 'new' ? '创建' : '重命名' }}</button>
        </div>
      </div>
    </div>

    <!-- 分组 新增/修改 弹框 -->
    <div class="modal-mask" v-if="grpModal.open" @click.self="grpModal.open=false">
      <div class="modal">
        <div class="modal-head">{{ grpModal.mode === 'new' ? '新增对比配置分组' : '修改分组「' + grpModal.form.name + '」' }}
          <button class="modal-x" @click="grpModal.open=false">✕</button></div>
        <div class="modal-body">
          <div class="field"><label>分组名称</label><input v-model="grpModal.form.name" placeholder="如 日常对比配置" /></div>
          <div class="field" style="margin-top:12px;">
            <label>成员（配置昵称，顿号/逗号/换行分隔）</label>
            <textarea v-model="grpModal.form.membersText" rows="6" placeholder="如 INXH、INVM、INVM_FACC"></textarea>
          </div>
          <div class="error-box" v-if="grpModal.err">{{ grpModal.err }}</div>
        </div>
        <div class="modal-foot">
          <button class="btn ghost" @click="grpModal.open=false">取消</button>
          <button class="btn primary" @click="saveGroup">保存</button>
        </div>
      </div>
    </div>

    <!-- 普通文本比对配置 新增/修改 弹框 -->
    <div class="modal-mask" v-if="tlModal.open" @click.self="tlModal.open=false">
      <div class="modal">
        <div class="modal-head">{{ tlModal.mode === 'new' ? '新增普通文本比对配置' : '修改普通文本比对配置「' + tlModal.form.nickname + '」' }}
          <button class="modal-x" @click="tlModal.open=false">✕</button></div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field"><label>昵称</label>
              <input v-model="tlModal.form.nickname" placeholder="如 TRXDTA整行" /></div>
            <div class="field"><label>配置组（可空；同组配置提交页可整组选择）</label>
              <input v-model="tlModal.form.group_name" placeholder="如 日报组" /></div>
            <div class="field mono"><label>文件名筛选（可空 = 全部；支持正则或 * ? 通配，逻辑名或原始文件名任一命中即纳入）</label>
              <input v-model="tlModal.form.file_regex" placeholder="如 01A*0D.sx1.gz.* 或 ^TRXDTA.*\.dat$ 或 *ATMP*" /></div>
            <div class="field mono"><label>主键字符位置区间（可空 = 整行作主键；1-based 如 3-5，多区间 1-3,8-10）</label>
              <input v-model="tlModal.form.key_positions" placeholder="如 3-5" /></div>
            <div class="field"><label>编码 A</label>
              <select v-model="tlModal.form.encoding_a"><option v-for="e in (encodings || ['auto','utf-8','cp037','cp500','cp1047','gb18030','latin-1'])" :value="e">{{ e }}</option></select></div>
            <div class="field"><label>编码 B</label>
              <select v-model="tlModal.form.encoding_b"><option v-for="e in (encodings || ['auto','utf-8','cp037','cp500','cp1047','gb18030','latin-1'])" :value="e">{{ e }}</option></select></div>
            <div class="field"><label>A 来源名称（可选）</label>
              <input v-model="tlModal.form.source_a" placeholder="默认 A" /></div>
            <div class="field"><label>B 来源名称（可选）</label>
              <input v-model="tlModal.form.source_b" placeholder="默认 B" /></div>
          </div>
          <div class="join-form-box" style="margin-top:10px;">
            <div class="jfb-head">🔗 文本连接对比 · 双向外联补充（可选）
              <label style="display:inline-flex;align-items:center;gap:6px;margin-left:10px;font-weight:400;">
                <input type="checkbox" v-model="tlModal.form.join_enabled" />启用关联
              </label>
            </div>
            <div class="form-grid" v-if="tlModal.form.join_enabled">
              <div class="field mono"><label>命名规则模板（支持 {key}、* ? 通配）</label>
                <input v-model="tlModal.form.join_file_pattern" placeholder="如 tl_{key}.txt" spellcheck="false" /></div>
              <div class="field mono"><label>取数列（1-based，多列 / 分隔，必填）</label>
                <input v-model="tlModal.form.join_fetch_seq" placeholder="如 2/3" /></div>
              <div class="field mono"><label>外联内键栏位（1-based；留空 = 直接取首条）</label>
                <input v-model="tlModal.form.join_target_key_seq" placeholder="如 1（可空）" /></div>
              <div class="field"><label>外联目录 A（留空 = A 源文件所在目录）</label>
                <input v-model="tlModal.form.join_dir_a" placeholder="可空" spellcheck="false" /></div>
              <div class="field"><label>外联目录 B（留空 = B 源文件所在目录）</label>
                <input v-model="tlModal.form.join_dir_b" placeholder="可空" spellcheck="false" /></div>
              <div class="field"><label>补充区标签（可空）</label>
                <input v-model="tlModal.form.join_label" placeholder="如 流水" /></div>
              <div class="field mono"><label>外联分隔符（留空默认「 | 」）</label>
                <input v-model="tlModal.form.join_delimiter" placeholder="留空默认 | " /></div>
              <div class="field"><label>外联编码（留空 = auto）</label>
                <input v-model="tlModal.form.join_encoding" placeholder="auto" /></div>
              <div class="field mono"><label>外联尾部前缀（留空默认 |||||）</label>
                <input v-model="tlModal.form.join_trailer_prefix" placeholder="留空默认 |||||" /></div>
            </div>
          </div>
          <div class="error-box" v-if="tlModal.err">{{ tlModal.err }}</div>
        </div>
        <div class="modal-foot">
          <button class="btn ghost" @click="tlModal.open=false">取消</button>
          <button class="btn primary" @click="saveTlConfig">保存</button>
        </div>
      </div>
    </div>

    <!-- 自定义格式对比配置 新增/修改 弹框（含关联补充取数） -->
    <div class="modal-mask" v-if="cfModal.open" @click.self="cfModal.open=false">
      <div class="modal">
        <div class="modal-head">{{ cfModal.mode === 'new' ? '新增自定义格式对比配置' : '修改自定义格式对比配置「' + cfModal.form.nickname + '」' }}
          <button class="modal-x" @click="cfModal.open=false">✕</button></div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field"><label>配置名称（必填，唯一）</label>
              <input v-model="cfModal.form.nickname" placeholder="如 MT950 对账标准配置" /></div>
            <div class="field mono"><label>段起始匹配式（正则，必填）</label>
              <div style="display:flex;gap:8px;">
                <input v-model="cfModal.form.start_pattern" placeholder="如 ^\{1:" spellcheck="false" style="flex:1;" />
                <button class="mini-btn" style="align-self:center;" @click="cfMt950" title="填入 MT950 报文示例">MT950 示例</button>
              </div></div>
            <div class="field mono"><label>段结束匹配式（可空 = 到下一段起始前）</label>
              <input v-model="cfModal.form.end_pattern" placeholder="如 ^-\}" spellcheck="false" /></div>
            <div class="field mono"><label>主键提取式（取捕获组 1；可空 = 段全文匹配）</label>
              <input v-model="cfModal.form.key_pattern" placeholder="如 :20:(\S+)" spellcheck="false" /></div>
            <div class="field mono"><label>场次排序（可空；行区间 1,21~36 或 /正则/；多组 ; 分隔）</label>
              <input v-model="cfModal.form.scene_sort" placeholder="如 1,21~36 或 /[0-9]{9}/" spellcheck="false" /></div>
            <div class="field"><label>批次标签（可空）</label><input v-model="cfModal.form.label" /></div>
            <div class="field"><label>A 来源名称（可空）</label><input v-model="cfModal.form.source_a" placeholder="默认 A" /></div>
            <div class="field"><label>B 来源名称（可空）</label><input v-model="cfModal.form.source_b" placeholder="默认 B" /></div>
          </div>
          <div class="join-form-box" style="margin-top:12px;">
            <div class="jfb-head">🔗 文本连接对比 · 双向外联补充（可选）
              <label style="display:inline-flex;align-items:center;gap:6px;margin-left:10px;font-weight:400;">
                <input type="checkbox" v-model="cfModal.form.join_enabled" />启用关联
              </label>
              <span class="hint">A、B 两侧分别链接外联文本，补充内容作为段尾新行追加展示；差异只高亮不计入段状态与统计</span>
            </div>
            <div class="form-grid" v-if="cfModal.form.join_enabled">
              <div class="field mono"><label>关联键提取式（正则取捕获组 1；留空 = 用段主键）</label>
                <input v-model="cfModal.form.join_key_pattern" placeholder="如 :20:(\S+)；可空用段主键" spellcheck="false" /></div>
              <div class="field mono"><label>:61 场次关联键提取式（可空 = 回退场次排序键）</label>
                <input v-model="cfModal.form.join_scene61_key_pattern" placeholder="可空回退场排序键" spellcheck="false" /></div>
              <div class="field mono"><label>命名规则模板（支持 {key}、* ? 通配、真 gzip 解压）</label>
                <input v-model="cfModal.form.join_file_pattern" placeholder="如 REF_{key}.txt" spellcheck="false" /></div>
              <div class="field mono"><label>取数列（外联文本 1-based，多列 / 分隔，必填）</label>
                <input v-model="cfModal.form.join_fetch_seq" placeholder="如 2/3" /></div>
              <div class="field mono"><label>外联内键栏位（1-based；留空 = 直接取首条记录）</label>
                <input v-model="cfModal.form.join_target_key_seq" placeholder="如 1（可空）" /></div>
              <div class="field"><label>外联目录 A（留空 = A 源文件所在目录）</label>
                <input v-model="cfModal.form.join_dir_a" placeholder="可空" spellcheck="false" /></div>
              <div class="field"><label>外联目录 B（留空 = B 源文件所在目录）</label>
                <input v-model="cfModal.form.join_dir_b" placeholder="可空" spellcheck="false" /></div>
              <div class="field"><label>补充区标签（可空）</label>
                <input v-model="cfModal.form.join_label" placeholder="如 客户信息" /></div>
              <div class="field mono"><label>外联分隔符（留空默认「 | 」）</label>
                <input v-model="cfModal.form.join_delimiter" placeholder="留空默认  |  " /></div>
              <div class="field"><label>外联编码（留空 = auto）</label>
                <input v-model="cfModal.form.join_encoding" placeholder="auto" /></div>
              <div class="field mono"><label>外联尾部前缀（留空默认 |||||）</label>
                <input v-model="cfModal.form.join_trailer_prefix" placeholder="留空默认 |||||" /></div>
            </div>
          </div>
          <div class="error-box" v-if="cfModal.err">{{ cfModal.err }}</div>
        </div>
        <div class="modal-foot">
          <button class="btn ghost" @click="cfModal.open=false">取消</button>
          <button class="btn primary" @click="saveCfConfig">保存</button>
        </div>
      </div>
    </div>
  </div>`,
};

/* ---------- 知识库管理页：知识关联分析的人工登记知识（新增/修改/删除 + 注入状态回显） ---------- */
const KnowledgePage = {
  components: { ListPager },
  setup() {
    const entries = ref([]); const err = ref(""); const busy = ref(false);
    const info = reactive({ enabled: false, nicks: [] });
    const kbQuery = ref("");
    async function load() {
      busy.value = true;
      try {
        const r = await api("/api/knowledge");
        entries.value = r.entries || [];
        info.enabled = !!r.enabled; info.nicks = r.nicks || [];
        err.value = "";
      } catch (e) { err.value = e.message; }
      finally { busy.value = false; }
    }
    onMounted(load);
    const filtered = computed(() => {
      const q = kbQuery.value.trim().toLowerCase();
      if (!q) return entries.value;
      return entries.value.filter(e =>
        [e.id, e.title, e.scope_nick, e.verdict, e.action]
          .some(v => (v || "").toLowerCase().indexOf(q) >= 0));
    });
    const pg = usePager(() => filtered.value, 50);
    watch(kbQuery, () => pg.reset());

    const kbModal = reactive({ open: false, mode: "new", err: "",
      form: { id: "", title: "", scope_nick: "", pattern: "", verdict: "", action: "归入已知项",
              basis: "", registered_at: "" } });
    function openNew() {
      kbModal.mode = "new"; kbModal.err = "";
      Object.assign(kbModal.form, { id: "", title: "", scope_nick: "", pattern: "", verdict: "",
        action: "归入已知项", basis: "", registered_at: "" });
      kbModal.open = true;
    }
    function openEdit(e) {
      kbModal.mode = "edit"; kbModal.err = "";
      Object.assign(kbModal.form, { id: e.id, title: e.title, scope_nick: e.scope_nick || "",
        pattern: e.pattern || "", verdict: e.verdict || "", action: e.action || "",
        basis: e.basis || "", registered_at: e.registered_at || "" });
      kbModal.open = true;
    }
    async function saveKb() {
      kbModal.err = "";
      if (!kbModal.form.title.trim()) { kbModal.err = "标题不能为空"; return; }
      try {
        const body = { title: kbModal.form.title, scope_nick: kbModal.form.scope_nick,
                       pattern: kbModal.form.pattern, verdict: kbModal.form.verdict,
                       action: kbModal.form.action, basis: kbModal.form.basis };
        if (kbModal.mode === "new") await jpost("/api/knowledge", body);
        else await api("/api/knowledge/" + encodeURIComponent(kbModal.form.id),
                       { method: "PUT", headers: { "Content-Type": "application/json" },
                         body: JSON.stringify(body) });
        kbModal.open = false;
        load();
        notify(kbModal.mode === "new" ? "知识条目已登记" : "知识条目已更新");
      } catch (e) { kbModal.err = "保存失败: " + e.message; }
    }
    async function deleteKb(e) {
      const ok = await askConfirm(`删除知识条目 ${e.id}「${e.title}」？已生成的分析报告不受影响（其引用的条目ID 不再回收复用）。`, { danger: true });
      if (!ok) return;
      try {
        await api("/api/knowledge/" + encodeURIComponent(e.id), { method: "DELETE" });
        notify("知识条目已删除");
        load();
      } catch (err2) { notify("删除失败: " + err2.message, "err"); }
    }
    return { entries, err, busy, info, kbQuery, filtered, pg, kbModal,
             openNew, openEdit, saveKb, deleteKb, load, fmtTime };
  },
  template: `
  <div>
    <PageHeader title="知识库管理" sub="知识关联分析的人工登记知识：已知项（命中后归入报告「已知项命中汇总」，不再作为新问题罗列）与背景知识（字段业务含义，供 AI 理解而非猜测）" />
    <!-- 🔒 锁闭只读标识：新增/修改/删除按钮置灰（后台 423 强校验兜底） -->
    <div class="card ro-banner" v-if="cfgLock.locked">
      <div class="card-body ro-banner-row">
        🔒 配置已锁闭：本页面为<b>只读</b>——查询、刷新可用；新增 / 修改 / 删除已置灰，
        如需变更请先到「设置」页解除锁闭。
      </div>
    </div>
    <div class="card">
      <div class="card-head">🔗 注入状态
        <div class="head-actions"><button class="mini-btn" @click="load" :disabled="busy">↻ 刷新</button></div>
      </div>
      <div class="card-body">
        <div v-if="info.enabled" class="hint" style="color:var(--eq-bar);">
          ✅ 知识关联分析已开启——白名单昵称：<template v-if="info.nicks.length"><span v-for="(n, i) in info.nicks" :key="n"><span v-if="i">、</span><b>{{ n }}</b></span></template><template v-else>（空：白名单为空，无任何对比会显示「关联知识分析」按钮）</template>
        </div>
        <div v-else class="hint">⛔ 知识关联分析未开启（knowledge-enabled = false）：所有对比的结果页不显示「关联知识分析」按钮。</div>
        <p class="hint" style="margin:8px 0 0;">开关与白名单在 config.ini [ai] 段：knowledge-enabled / knowledge-nicks（对比配置裸昵称，逗号分隔），修改后<b>重启生效</b>；条目按「适用范围」二次过滤——留空为全局条目（所有开启对比注入），填裸昵称则仅该对比注入。</p>
      </div>
    </div>
    <div class="card">
      <div class="card-head">🧠 知识条目（{{ entries.length }} 条）
        <div class="head-actions">
          <ListPager :page="pg.page" :pages="pg.pages" :total="pg.total" :size="pg.size" @go="pg.go" @resize="pg.resize" />
          <button class="mini-btn" @click="load" :disabled="busy">↻ 刷新</button>
          <button class="mini-btn" @click="openNew" :disabled="cfgLock.locked" title="配置已锁闭：新增不可用">＋ 新增条目</button>
        </div>
      </div>
      <div class="card-body">
        <div class="sec-search">
          <label>搜索 <input v-model="kbQuery" placeholder="按 ID / 标题 / 适用范围 / 判定 / 处理" style="width:280px;" /></label>
        </div>
        <div class="error-box" v-if="err">{{ err }}</div>
        <div class="empty" v-if="!filtered.length">尚无知识条目。建议从 AI 分析报告中的已知重复项提炼：特征写值形态（如 yyyyMMddHHmmss 平移），依据写何时如何确认。</div>
        <div v-else style="overflow-x:auto;">
          <table class="discard-table">
            <thead><tr><th>ID</th><th>标题</th><th>适用范围</th><th>特征</th><th>判定</th><th>处理</th><th>登记</th><th style="width:130px;">操作</th></tr></thead>
            <tbody>
              <tr v-for="e in pg.paged" :key="e.id">
                <td><b>{{ e.id }}</b></td>
                <td>{{ e.title }}</td>
                <td><span class="group-badge" v-if="!e.scope_nick">全局</span><span v-else>{{ e.scope_nick }}</span></td>
                <td class="vals">{{ e.pattern || '—' }}</td>
                <td>{{ e.verdict || '—' }}</td>
                <td>{{ e.action || '归入已知项' }}</td>
                <td>{{ e.registered_at || '—' }}</td>
                <td>
                  <button class="mini-btn" @click="openEdit(e)" :disabled="cfgLock.locked"
                          :title="cfgLock.locked ? '配置已锁闭：修改不可用（只读）' : '修改该条目'">✏️ 修改</button>
                  <button class="mini-btn" @click="deleteKb(e)" :disabled="cfgLock.locked"
                          :title="cfgLock.locked ? '配置已锁闭：删除不可用（只读）' : '删除该条目'">🗑 删除</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="hint" style="margin:8px 0 0;">条目五要素：适用范围（留空=全局 / 裸昵称）、特征（值形态描述，未来支持正则预匹配）、判定、处理（建议：归入已知项 / 降级提示 / 仅供参考）、依据（何时如何确认）；ID 自动分配（K-xxx），删除不复用。</p>
      </div>
    </div>

    <!-- 条目 新增/修改 弹框 -->
    <div class="modal-mask" v-if="kbModal.open" @click.self="kbModal.open=false">
      <div class="modal">
        <div class="modal-head">{{ kbModal.mode === 'new' ? '新增知识条目' : '修改知识条目「' + kbModal.form.id + '」' }}
          <button class="modal-x" @click="kbModal.open=false">✕</button></div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field"><label>标题 *</label><input v-model="kbModal.form.title" placeholder="如 更新时间批次时间戳平移" /></div>
            <div class="field"><label>适用范围（留空 = 全局；填对比配置裸昵称）</label><input v-model="kbModal.form.scope_nick" placeholder="如 客户信息表" /></div>
            <div class="field" style="grid-column:1/-1;"><label>特征（值形态描述，供 AI 匹配差异表现）</label>
              <textarea v-model="kbModal.form.pattern" rows="2" placeholder="如 A→B 均为 yyyyMMddHHmmss 形态，B≥A 且整列同向平移"></textarea></div>
            <div class="field"><label>判定（如 已知表示差异 / 已知默认值差异 / 背景知识）</label><input v-model="kbModal.form.verdict" placeholder="已知表示差异（导出批次时间不同）" /></div>
            <div class="field"><label>处理（建议：归入已知项 / 降级提示 / 仅供参考）</label><input v-model="kbModal.form.action" placeholder="归入已知项" /></div>
            <div class="field" style="grid-column:1/-1;"><label>依据（何时、如何确认）</label>
              <textarea v-model="kbModal.form.basis" rows="2" placeholder="如 2026-11 三次作业复核确认，源头为导出脚本"></textarea></div>
            <div class="field" v-if="kbModal.mode === 'edit'"><label>登记日期（留空保留原值）</label><input v-model="kbModal.form.registered_at" placeholder="YYYY-MM-DD" /></div>
          </div>
          <div class="error-box" v-if="kbModal.err">{{ kbModal.err }}</div>
        </div>
        <div class="modal-foot">
          <button class="btn ghost" @click="kbModal.open=false">取消</button>
          <button class="btn primary" @click="saveKb">保存</button>
        </div>
      </div>
    </div>
  </div>`,
};

const App = {
  components: { SubmitForm, JobList, BatchView, ResultView, SettingsPage, SplitPage, SplitResultView,
                TaskManagerPage, ReportPage, ReportBatchView, ReportResultView,
                CustomPage, CustomBatchView, CustomResultView, BatchSummaryPage, ConfigManagePage, KnowledgePage,
                TextLinePage, TextLineBatchView, TextLineResultView,
                AppDialog, AppChoice, AppBusy, AppToast },
  setup() {
    const tab = ref("submit");
    const jobId = ref(null);
    const batchId = ref(null);
    const backBatch = ref(null);   // 结果页从某批次进入时记录，用于返回
    const backTab = ref(null);     // 从任务管理进入结果/批次时记录，返回按钮回到任务管理
    const resultNonce = ref(0);    // 自增令牌：即使 job_id 不变（就地重跑）也强制结果页重挂载刷新
    const splitJobId = ref(null);  // 当前查看的拆分作业
    const reportBatchId = ref(null); // 当前查看的报表对比批次
    const reportJobId = ref(null);   // 当前查看的报表对比作业
    const summaryBatchId = ref(null); // 批次情况总结页当前批次
    const summaryBackTab = ref("jobs"); // 总结页返回目标（批次详情来源）
    const encodings = ref(["auto", "utf-8"]);
    onMounted(async () => {
      try { const r = await api("/api/encodings"); encodings.value = r.encodings; } catch (e) {}
      loadLockState(); // 配置锁闭状态（设置页模糊只读、写请求前置拦截均依赖）
    });
    function onSubmitted(ids) {
      if (ids && ids.length) { jobId.value = ids[0]; backBatch.value = null; resultNonce.value++; tab.value = "result"; }
    }
    function onBatched(bid) { batchId.value = bid; tab.value = "batch"; }
    function openJob(id) { jobId.value = id; backBatch.value = null; backTab.value = null; resultNonce.value++; tab.value = "result"; }
    function openBatch(id) { batchId.value = id; backTab.value = null; tab.value = "batch"; }
    function openChild(id) { jobId.value = id; backBatch.value = batchId.value; resultNonce.value++; tab.value = "result"; }
    // 任务管理页跳转：记录来源，结果/批次页返回时回到任务管理
    function openJobFromTasks(id) { jobId.value = id; backBatch.value = null; backTab.value = "tasks"; resultNonce.value++; tab.value = "result"; }
    function openBatchFromTasks(id) { batchId.value = id; backTab.value = "tasks"; tab.value = "batch"; }
    // 就地重跑后：保留 backBatch（仍可返回批次），仅刷新结果页
    function onRerun(id) { jobId.value = id; resultNonce.value++; tab.value = "result"; }
    // 结果页返回：从批次进入则回批次页（批次页返回再按来源处理）；从任务管理直接进入则回任务管理；否则回作业列表
    function onResultBack() {
      if (backBatch.value) { tab.value = "batch"; return; }
      if (backTab.value === "tasks") { tab.value = "tasks"; return; }
      tab.value = "jobs";
    }
    function backToJobs() { tab.value = backTab.value === "tasks" ? "tasks" : "jobs"; }
    function openSplit(id) { splitJobId.value = id; tab.value = "splitresult"; }
    const splitEditNick = ref("");
    function editSplitConfig(nick) { splitEditNick.value = nick || ""; tab.value = "split"; }
    // 报表对比导航（fromJobs：从结果界面进入时，返回键回作业列表而非报表对比页）
    const reportBackTab = ref("report");
    function openReportBatch(id, from) { reportBackTab.value = from === "jobs" ? "jobs" : "report"; reportBatchId.value = id; tab.value = "reportbatch"; }
    function openReportJob(id) { reportJobId.value = id; tab.value = "reportresult"; }
    // 自定义格式对比导航
    const customBatchId = ref(null); // 当前查看的自定义格式对比批次
    const customJobId = ref(null);   // 当前查看的自定义格式对比作业
    function openCustomBatch(id) { customBatchId.value = id; tab.value = "custombatch"; }
    function openCustomJob(id) { customJobId.value = id; tab.value = "customresult"; }
    // 普通文本比对导航
    const textLineBatchId = ref(null); // 当前查看的普通文本比对批次
    const textLineJobId = ref(null);   // 当前查看的普通文本比对作业
    function openTextLineBatch(id) { textLineBatchId.value = id; tab.value = "textlinebatch"; }
    function openTextLineJob(id) { textLineJobId.value = id; tab.value = "textlineresult"; }
    // 批次情况总结页导航：记录来源批次 tab，返回时回到对应批次详情
    const SUMMARY_BACK = { batch: "返回批次详情", reportbatch: "返回报表批次", custombatch: "返回自定义批次", textlinebatch: "返回普通文本比对批次" };
    function openSummary(id, back) {
      summaryBatchId.value = id;
      summaryBackTab.value = back || "jobs";
      tab.value = "batchreport";
    }
    const summaryBackText = computed(() => SUMMARY_BACK[summaryBackTab.value] || "返回作业列表");
    return { tab, jobId, batchId, backBatch, backTab, resultNonce, splitJobId, encodings, splitEditNick, editSplitConfig,
             reportBatchId, reportJobId, reportBackTab, customBatchId, customJobId,
             textLineBatchId, textLineJobId,
             summaryBatchId, summaryBackTab, summaryBackText,
             onSubmitted, onBatched, openJob, openBatch, openChild, openJobFromTasks,
             openBatchFromTasks, onRerun, onResultBack, backToJobs, openSplit,
             openReportBatch, openReportJob, openCustomBatch, openCustomJob, openSummary,
             openTextLineBatch, openTextLineJob };
  },
  template: `
  <div class="app-header">
    <div class="logo"><span class="dot"></span> TextDiff</div>
    <button class="nav-btn" :class="tab==='submit'?'active':''" @click="tab='submit'">🆚 新建对比</button>
    <button class="nav-btn" :class="tab==='ctis'?'active':''" @click="tab='ctis'">🗂 CTIS对比</button>
    <button class="nav-btn" :class="['report','reportbatch','reportresult'].includes(tab)?'active':''" @click="tab='report'">🧾 报表对比</button>
    <button class="nav-btn" :class="['custom','custombatch','customresult'].includes(tab)?'active':''" @click="tab='custom'">📐 自定义格式对比</button>
    <button class="nav-btn" :class="['textline','textlinebatch','textlineresult'].includes(tab)?'active':''" @click="tab='textline'">📄 普通文本比对</button>
    <button class="nav-btn" :class="['split','splitresult'].includes(tab)?'active':''" @click="tab='split'">🪓 文本拆分</button>
    <div class="spacer"></div>
    <button class="nav-btn" :class="['jobs','batch','batchreport'].includes(tab)?'active':''" @click="tab='jobs'">📋 作业列表</button>
    <button class="nav-btn" :class="tab==='tasks'?'active':''" @click="tab='tasks'">🗂 任务管理</button>
    <button class="nav-btn" :class="tab==='configmgr'?'active':''" @click="tab='configmgr'">⚙️ 配置管理</button>
    <button class="nav-btn" :class="tab==='knowledge'?'active':''" @click="tab='knowledge'">🧠 知识库</button>
    <span class="nav-divider"></span>
    <button class="nav-btn" :class="tab==='result'?'active':''" @click="tab='result'" :disabled="!jobId">📊 结果</button>
    <button class="nav-btn" :class="tab==='settings'?'active':''" @click="tab='settings'">🔧 设置</button>
  </div>
  <div class="container">
    <SubmitForm v-if="tab==='submit'" :encodings="encodings" @submitted="onSubmitted" @batched="onBatched" />
    <SubmitForm v-else-if="tab==='ctis'" :encodings="encodings" :ctis="true" @submitted="onSubmitted" @batched="onBatched" />
    <ReportPage v-else-if="tab==='report'" @open-batch="openReportBatch" />
    <ReportBatchView v-else-if="tab==='reportbatch' && reportBatchId" :batch-id="reportBatchId" :key="reportBatchId"
                     :back-text="reportBackTab === 'jobs' ? '返回作业列表' : '返回报表对比'"
                     @open="openReportJob" @summary="openSummary(reportBatchId, 'reportbatch')" @back="tab = reportBackTab" />
    <ReportResultView v-else-if="tab==='reportresult' && reportJobId" :job-id="reportJobId" :key="reportJobId"
                      @back="tab='reportbatch'" />
    <CustomPage v-else-if="tab==='custom'" @open-batch="openCustomBatch" />
    <CustomBatchView v-else-if="tab==='custombatch' && customBatchId" :batch-id="customBatchId" :key="customBatchId"
                     @open="openCustomJob" @summary="openSummary(customBatchId, 'custombatch')" @back="tab='custom'" />
    <CustomResultView v-else-if="tab==='customresult' && customJobId" :job-id="customJobId" :key="customJobId"
                      @back="tab='custombatch'" />
    <TextLinePage v-else-if="tab==='textline'" :encodings="encodings" @open-batch="openTextLineBatch" />
    <TextLineBatchView v-else-if="tab==='textlinebatch' && textLineBatchId" :batch-id="textLineBatchId" :key="textLineBatchId"
                       @open="openTextLineJob" @summary="openSummary(textLineBatchId, 'textlinebatch')" @back="tab='textline'" />
    <TextLineResultView v-else-if="tab==='textlineresult' && textLineJobId" :job-id="textLineJobId" :key="textLineJobId"
                        @back="tab='textlinebatch'" />
    <JobList v-else-if="tab==='jobs'" @open="openJob" @open-batch="openBatch" @open-split="openSplit"
             @open-report-batch="openReportBatch" @open-custom-batch="openCustomBatch"
             @open-textline-batch="openTextLineBatch" />
    <TaskManagerPage v-else-if="tab==='tasks'" @open="openJobFromTasks" @open-batch="openBatchFromTasks" />
    <SplitPage v-else-if="tab==='split'" @open-split="openSplit" :edit-nick="splitEditNick" />
    <SplitResultView v-else-if="tab==='splitresult' && splitJobId" :job-id="splitJobId" :key="splitJobId" @back="backToJobs" />
    <BatchView v-else-if="tab==='batch' && batchId" :batch-id="batchId" :key="batchId" @open="openChild"
               @summary="openSummary(batchId, 'batch')" @back="backToJobs" />
    <ResultView v-else-if="tab==='result' && jobId" :job-id="jobId" :key="jobId + '-' + resultNonce" :encodings="encodings"
                :back-batch="backBatch" :back-tasks="backTab==='tasks'" @rerun="onRerun" @back="onResultBack" />
    <BatchSummaryPage v-else-if="tab==='batchreport' && summaryBatchId" :batch-id="summaryBatchId"
                      :key="summaryBatchId" :back-text="summaryBackText"
                      @back="tab = summaryBackTab" />
    <ConfigManagePage v-else-if="tab==='configmgr'" :encodings="encodings" />
    <KnowledgePage v-else-if="tab==='knowledge'" />
    <SettingsPage v-else-if="tab==='settings'" @edit-split-config="editSplitConfig" />
    <AppDialog />
    <AppChoice />
    <AppBusy />
    <AppToast />
  </div>`,
};

createApp(App).component("PageHeader", PageHeader).component("ListPager", ListPager)
  .component("FoldHint", FoldHint)
  .component("DiscardTable", DiscardTable).component("DiscardCard", DiscardCard).mount("#app");
