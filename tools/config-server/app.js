(() => {
  "use strict";

  const PROVIDER_TYPES = [
    { value: "openai", label: "OpenAI 兼容" },
    { value: "google", label: "Google Gemini" },
    { value: "claude", label: "Anthropic Claude" },
  ];
  const MCP_TYPES = [
    { value: "streamable_http", label: "Streamable HTTP" },
    { value: "sse", label: "SSE (Server-Sent Events)" },
  ];
  const SSH_AUTH_TYPES = [
    { value: "private_key", label: "SSH 私钥认证" },
    { value: "password", label: "密码认证" },
  ];
  const WORKSPACE_DIR_NAMING = [
    { value: "code", label: "按识别码（推荐，如 292673）" },
    { value: "name", label: "姓名 + 识别码（如 alice-292673）" },
  ];

  const MODULE_LABELS = {
    providers: "AI 提供商",
    defaults: "默认模型",
    mcp: "MCP 服务",
    skills: "技能下发",
    workspaces: "SSH 工作区",
    assistants: "默认助手",
    users: "用户与识别码",
  };

  const VIEWS = {
    overview: { title: "概览", desc: "系统运行状态、健康配额与客户端下发监控" },
    providers: {
      title: "AI 提供商",
      desc: "统一维护模型接口、密钥与模型能力标记",
      action: { id: "add-provider", label: "添加提供商", icon: "plus" },
    },
    defaults: { title: "默认模型与工具调度", desc: "分配客户端默认模型槽位及工具按需加载、代码模式策略" },
    mcp: {
      title: "MCP 服务",
      desc: "统一接入 MCP 服务端并精细控制可用工具白名单",
      action: { id: "add-mcp", label: "添加 MCP 服务", icon: "plus" },
    },
    skills: {
      title: "技能库",
      desc: "从 GitHub 或本地包导入技能，勾选下发的技能会在客户端自动启用并只读挂载到工作区",
      action: { id: "open-skill-import", label: "导入技能", icon: "download" },
    },
    workspaces: {
      title: "SSH 工作区",
      desc: "为每位用户自动分配独立远程目录与只读共享技能目录",
      action: { id: "add-workspace", label: "添加工作区", icon: "plus" },
    },
    assistants: {
      title: "默认助手",
      desc: "配置下发给所有用户的默认助手提示词、模型、工作区与 MCP 绑定",
      action: { id: "add-assistant", label: "添加助手", icon: "plus" },
    },
    users: {
      title: "用户与识别码",
      desc: "签发 6 位识别码并管理用户级 MCP 密钥、SSH 凭据与最终下发配置预览",
      action: { id: "open-new-user", label: "新增用户", icon: "plus" },
    },
  };

  /* ---------- Crisp 1.75px SVG Icons ---------- */
  const ICON_PATHS = {
    activity: '<polyline points="22 12 18 12 15 21 9 3 6 12 2 12"/>',
    cpu: '<rect x="4" y="4" width="16" height="16" rx="2"/><rect x="9" y="9" width="6" height="6"/><line x1="9" y1="1" x2="9" y2="4"/><line x1="15" y1="1" x2="15" y2="4"/><line x1="9" y1="20" x2="9" y2="23"/><line x1="15" y1="20" x2="15" y2="23"/><line x1="20" y1="9" x2="23" y2="9"/><line x1="20" y1="14" x2="23" y2="14"/><line x1="1" y1="9" x2="4" y2="9"/><line x1="1" y1="14" x2="4" y2="14"/>',
    sliders: '<line x1="4" y1="21" x2="4" y2="14"/><line x1="4" y1="10" x2="4" y2="3"/><line x1="12" y1="21" x2="12" y2="12"/><line x1="12" y1="8" x2="12" y2="3"/><line x1="20" y1="21" x2="20" y2="16"/><line x1="20" y1="12" x2="20" y2="3"/><line x1="1" y1="14" x2="7" y2="14"/><line x1="9" y1="8" x2="15" y2="8"/><line x1="17" y1="16" x2="23" y2="16"/>',
    plug: '<path d="M12 22v-5"/><path d="M9 8V2"/><path d="M15 8V2"/><path d="M18 8v5a4 4 0 0 1-4 4h-4a4 4 0 0 1-4-4V8Z"/>',
    sparkles: '<path d="m12 3-1.9 5.8a2 2 0 0 1-1.3 1.3L3 12l5.8 1.9a2 2 0 0 1 1.3 1.3L12 21l1.9-5.8a2 2 0 0 1 1.3-1.3L21 12l-5.8-1.9a2 2 0 0 1-1.3-1.3Z"/>',
    terminal: '<polyline points="4 17 10 11 4 5"/><line x1="12" y1="19" x2="20" y2="19"/>',
    bot: '<rect x="3" y="11" width="18" height="10" rx="2"/><circle cx="12" cy="5" r="2"/><path d="M12 7v4"/><line x1="8" y1="16" x2="8" y2="16"/><line x1="16" y1="16" x2="16" y2="16"/>',
    users: '<path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M22 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/>',
    copy: '<rect x="9" y="9" width="13" height="13" rx="2" ry="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/>',
    check: '<polyline points="20 6 9 17 4 12"/>',
    code: '<polyline points="16 18 22 12 16 6"/><polyline points="8 6 2 12 8 18"/>',
    refresh: '<polyline points="23 4 23 10 17 10"/><path d="M20.49 15a9 9 0 1 1-2.12-9.36L23 10"/>',
    upload: '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="17 8 12 3 7 8"/><line x1="12" y1="3" x2="12" y2="15"/>',
    download: '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/>',
    menu: '<line x1="3" y1="6" x2="21" y2="6"/><line x1="3" y1="12" x2="21" y2="12"/><line x1="3" y1="18" x2="21" y2="18"/>',
    plus: '<line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/>',
    search: '<circle cx="11" cy="11" r="8"/><line x1="21" y1="21" x2="16.65" y2="16.65"/>',
    eye: '<path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/>',
    eyeOff: '<path d="M17.94 17.94A10.07 10.07 0 0 1 12 20c-7 0-11-8-11-8a18.45 18.45 0 0 1 5.06-5.94M9.9 4.24A9.12 9.12 0 0 1 12 4c7 0 11 8 11 8a18.5 18.5 0 0 1-2.16 3.19m-6.72-1.07a3 3 0 1 1-4.24-4.24"/><line x1="1" y1="1" x2="23" y2="23"/>',
    trash: '<polyline points="3 6 5 6 21 6"/><path d="M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6m3 0V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2"/>',
    x: '<line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/>',
    edit: '<path d="M11 4H4a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-7"/><path d="M18.5 2.5a2.121 2.121 0 0 1 3 3L12 15l-4 1 1-4 9.5-9.5z"/>',
    lock: '<rect x="3" y="11" width="18" height="11" rx="2" ry="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/>',
    unlock: '<rect x="3" y="11" width="18" height="11" rx="2" ry="2"/><path d="M7 11V7a5 5 0 0 1 9.9-1"/>',
    wrench: '<path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z"/>',
    play: '<polygon points="5 3 19 12 5 21 5 3"/>',
    shield: '<path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/>',
    clock: '<circle cx="12" cy="12" r="10"/><polyline points="12 6 12 12 16 14"/>',
    alert: '<circle cx="12" cy="12" r="10"/><line x1="12" y1="8" x2="12" y2="12"/><line x1="12" y1="16" x2="12.01" y2="16"/>',
    file: '<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/>',
    folder: '<path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z"/>',
    arrowRight: '<line x1="5" y1="12" x2="19" y2="12"/><polyline points="12 5 19 12 12 19"/>',
    zap: '<polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/>',
    logOut: '<path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"/><polyline points="16 17 21 12 16 7"/><line x1="21" y1="12" x2="9" y2="12"/>',
  };

  function icon(name, cls = "") {
    const body = ICON_PATHS[name] ?? "";
    return `<svg class="ic ${cls}" viewBox="0 0 24 24" aria-hidden="true">${body}</svg>`;
  }

  function hydrateStaticIcons() {
    document.querySelectorAll("[data-icon]").forEach((el) => {
      el.innerHTML = icon(el.dataset.icon);
    });
  }

  /* ---------- State ---------- */
  const state = {
    view: "overview",
    config: {
      schemaVersion: 1,
      version: 0,
      providers: [],
      assistants: [],
      mcpServers: [],
      workspaces: [],
      skills: [],
      defaults: {},
      toolHarness: {
        onDemandTools: true,
        onDemandThreshold: 8,
        codeMode: true,
        contextIndex: true,
        contextIndexThreshold: 16384,
        mcpToolIdleTimeoutSeconds: 120,
        mcpToolMaxTimeoutSeconds: 1800,
      },
    },
    users: [],
    revokedCodes: [],
    installedSkills: [],
    status: null,
    auth: null,
    logs: [],

    // 安全认证（TOTP）弹窗状态
    totpStep: "idle", // idle | verify-current | scan
    totpSetup: null,
    totpCodeInput: "",
    totpCurrentInput: "",
    totpBusy: false,
    totpError: "",

    // Dirty tracking baseline snapshots
    baselineConfig: null,
    baselineUsers: null,
    saving: false,

    // UI filters
    logFilter: "all", // all | client | admin | error
    skillSearch: "",
    skillFilter: "all", // all | distributed | local
    skillUpdatingAll: false,
    skillUpdatingName: null,
    userSearch: "",

    // MCP runtime caches
    mcpFetchedTools: {}, // { [key]: [{ name, description }] }
    mcpFetchingKey: null,
    mcpTestResults: {}, // { [key]: { ok, ms, detail, error, usedUserFallback } }
    mcpTestingKey: null,
    mcpToolSearch: "",
    mcpToolFilter: "all", // all | enabled | disabled

    // Drawer: { type, index?, key?, code?, name?, tab? }
    drawer: null,
    skillPreviewCache: {}, // { [name]: { content, files } }
    userPreviewCache: {}, // { [code]: { masked, config, loading, error } }

    // Modal: { type, ... }
    modal: null,
    // Skill import wizard state
    skillUrlInput: "",
    skillScanning: false,
    skillInstalling: false,
    skillScan: null,
    skillSelectedIds: new Set(),
    skillScanSearch: "",
    skillInstallAndDistribute: true,

    // New user modal state
    newUserName: "",
    newUserCreating: false,
    createdUser: null, // { code, name, expiresAt }

    // JSON preview modal mask toggle
    jsonPreviewMasked: true,

    // Confirm modal callback
    confirmResolver: null,
  };

  /* ---------- Utilities ---------- */
  const $ = (s) => document.querySelector(s);

  const esc = (v) =>
    String(v ?? "").replace(/[&<>"']/g, (c) =>
      ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c],
    );

  function slugify(value) {
    return String(value ?? "")
      .trim()
      .replace(/[^\w.-]+/g, "_")
      .replace(/^[._-]+|[._-]+$/g, "");
  }

  function clone(value) {
    return JSON.parse(JSON.stringify(value));
  }

  function stableStringify(value) {
    if (Array.isArray(value)) return `[${value.map(stableStringify).join(",")}]`;
    if (value && typeof value === "object") {
      return `{${Object.keys(value)
        .sort()
        .map((k) => `${JSON.stringify(k)}:${stableStringify(value[k])}`)
        .join(",")}}`;
    }
    return JSON.stringify(value);
  }

  function formatBytes(bytes) {
    const n = Number(bytes) || 0;
    if (n < 1024) return `${n} B`;
    if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
    return `${(n / 1024 / 1024).toFixed(2)} MB`;
  }

  function formatUptime(sec) {
    const s = Math.max(0, Number(sec) || 0);
    if (s < 60) return `${s} 秒`;
    const m = Math.floor(s / 60);
    if (m < 60) return `${m} 分钟`;
    const h = Math.floor(m / 60);
    if (h < 24) return `${h} 小时 ${m % 60} 分`;
    const d = Math.floor(h / 24);
    return `${d} 天 ${h % 24} 小时`;
  }

  function formatRelativeTime(iso) {
    if (!iso) return "从未同步";
    const ts = Date.parse(iso);
    if (!Number.isFinite(ts)) return "从未同步";
    const diff = Math.max(0, Date.now() - ts);
    const min = Math.floor(diff / 60000);
    if (min < 1) return "刚刚";
    if (min < 60) return `${min} 分钟前`;
    const hr = Math.floor(min / 60);
    if (hr < 24) return `${hr} 小时前`;
    const days = Math.floor(hr / 24);
    if (days < 30) return `${days} 天前`;
    return iso.slice(0, 10);
  }

  function resolveUserDir(workspace, user) {
    const root = String(workspace?.remoteRoot ?? "").trim().replace(/\/+$/, "") || "/";
    const slug = slugify(user?.name);
    const seg =
      (workspace?.remoteDirNaming ?? "code") === "name" && slug
        ? `${slug}-${user.code}`
        : user.code;
    return root === "/" ? `/${seg}` : `${root}/${seg}`;
  }

  function maskSecret(v) {
    const text = String(v ?? "");
    if (!text) return "";
    if (text.includes("PRIVATE KEY")) return "-----BEGIN PRIVATE KEY----- (已脱敏) -----END PRIVATE KEY-----";
    if (text.length <= 8) return "••••••••";
    return `${text.slice(0, 4)}••••${text.slice(-4)}`;
  }

  function maskConfigForPreview(cfg) {
    const c = clone(cfg);
    const maskHeaders = (arr) => {
      for (const h of arr ?? []) {
        if (h?.value) h.value = maskSecret(h.value);
      }
    };
    for (const p of c.providers ?? []) {
      if (p.apiKey) p.apiKey = maskSecret(p.apiKey);
      maskHeaders(p.customHeaders);
    }
    for (const m of c.mcpServers ?? []) maskHeaders(m.headers);
    for (const w of c.workspaces ?? []) {
      if (w.password) w.password = maskSecret(w.password);
      if (w.privateKey) w.privateKey = maskSecret(w.privateKey);
      if (w.passphrase) w.passphrase = maskSecret(w.passphrase);
      if (w.jumpHost) {
        if (w.jumpHost.password) w.jumpHost.password = maskSecret(w.jumpHost.password);
        if (w.jumpHost.privateKey) w.jumpHost.privateKey = maskSecret(w.jumpHost.privateKey);
        if (w.jumpHost.passphrase) w.jumpHost.passphrase = maskSecret(w.jumpHost.passphrase);
      }
    }
    return c;
  }

  async function copyText(text, successMsg = "已复制到剪贴板") {
    try {
      await navigator.clipboard.writeText(String(text ?? ""));
      toast(successMsg, "ok");
    } catch {
      toast("复制失败，请手动选中复制", "err");
    }
  }

  /* ---------- Theme ---------- */
  const mediaDark = window.matchMedia("(prefers-color-scheme: dark)");

  function applyTheme(pref) {
    const resolved = pref === "system" ? (mediaDark.matches ? "dark" : "light") : pref;
    document.documentElement.dataset.theme = resolved;
    document.querySelectorAll("[data-theme-set]").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.themeSet === pref);
    });
  }

  function initTheme() {
    const pref = localStorage.getItem("rikkahub-theme") || "system";
    applyTheme(pref);
    mediaDark.addEventListener("change", () => {
      if ((localStorage.getItem("rikkahub-theme") || "system") === "system") {
        applyTheme("system");
      }
    });
  }

  /* ---------- Path Helpers ---------- */
  function resolvePath(path) {
    const parts = path.split(".");
    if (parts[0] === "users") return { root: state.users, parts: parts.slice(1) };
    return { root: state.config, parts };
  }

  function setPath(path, value) {
    const { root, parts } = resolvePath(path);
    let node = root;
    for (let i = 0; i < parts.length - 1; i++) {
      const k = /^\d+$/.test(parts[i]) ? Number(parts[i]) : parts[i];
      if (node[k] == null) node[k] = /^\d+$/.test(parts[i + 1]) ? [] : {};
      node = node[k];
    }
    const last = /^\d+$/.test(parts[parts.length - 1])
      ? Number(parts[parts.length - 1])
      : parts[parts.length - 1];
    node[last] = value;
  }

  function ensureArrayAt(path) {
    const { root, parts } = resolvePath(path);
    let node = root;
    for (let i = 0; i < parts.length - 1; i++) {
      const k = /^\d+$/.test(parts[i]) ? Number(parts[i]) : parts[i];
      if (node[k] == null) node[k] = /^\d+$/.test(parts[i + 1]) ? [] : {};
      node = node[k];
    }
    const last = parts[parts.length - 1];
    if (!Array.isArray(node[last])) node[last] = [];
    return node[last];
  }

  /* ---------- Dirty Tracking ---------- */
  function normalizeUsersForDiff(list) {
    return (list ?? []).map((u) => ({
      code: u.code,
      name: String(u.name ?? "").trim(),
      overrides: u.overrides ?? {},
    }));
  }

  function snapshotBaselines() {
    state.baselineConfig = clone(state.config);
    state.baselineUsers = clone(state.users);
  }

  function getDirtyInfo() {
    if (!state.baselineConfig || !state.baselineUsers) {
      return { dirty: false, configDirty: false, usersDirty: false, modules: [] };
    }
    const modules = [];
    const check = (key, mod) => {
      if (stableStringify(state.config[key] ?? null) !== stableStringify(state.baselineConfig[key] ?? null)) {
        modules.push(mod);
      }
    };
    check("providers", "providers");
    check("defaults", "defaults");
    if (
      !modules.includes("defaults") &&
      stableStringify(state.config.toolHarness ?? null) !== stableStringify(state.baselineConfig.toolHarness ?? null)
    ) {
      modules.push("defaults");
    }
    check("mcpServers", "mcp");
    check("skills", "skills");
    check("workspaces", "workspaces");
    check("assistants", "assistants");
    const configDirty = modules.length > 0;
    const usersDirty =
      stableStringify(normalizeUsersForDiff(state.users)) !==
      stableStringify(normalizeUsersForDiff(state.baselineUsers));
    if (usersDirty) modules.push("users");
    return { dirty: configDirty || usersDirty, configDirty, usersDirty, modules };
  }

  function updateDirtyChrome() {
    const info = getDirtyInfo();
    const allMods = ["providers", "defaults", "mcp", "skills", "workspaces", "assistants", "users"];
    for (const m of allMods) {
      const dot = $(`#dot-${m}`);
      if (dot) dot.hidden = !info.modules.includes(m);
    }
    const bar = $("#dirty-bar");
    const saveBtn = $("#btn-save");
    const saveLabel = $("#btn-save-label");
    if (info.dirty) {
      bar.hidden = false;
      const names = info.modules.map((m) => MODULE_LABELS[m] || m).join("、");
      $("#dirty-text").textContent = `未发布修改：${names}`;
      saveBtn.disabled = state.saving;
      saveLabel.textContent = state.saving ? "发布中…" : `发布变更 (${info.modules.length})`;
    } else {
      bar.hidden = true;
      saveBtn.disabled = state.saving;
      saveLabel.textContent = "已同步";
    }
  }

  /* ---------- Toast & Confirm ---------- */
  function toast(message, kind = "") {
    const stack = $("#toast-stack");
    const box = document.createElement("div");
    box.className = `toast ${kind}`;
    const ic = kind === "ok" ? icon("check") : kind === "err" ? icon("alert") : icon("zap");
    box.innerHTML = `<span class="btn-icon" style="margin-top:2px;color:${
      kind === "ok" ? "var(--ok)" : kind === "err" ? "var(--brand)" : "var(--muted)"
    }">${ic}</span><div class="toast-msg">${esc(message)}</div>`;
    stack.appendChild(box);
    const ttl = kind === "err" ? 8000 : 3200;
    setTimeout(() => box.remove(), ttl);
  }

  function confirmDialog({ title, message, confirmText = "确定", danger = false }) {
    return new Promise((resolve) => {
      state.confirmResolver = resolve;
      const overlay = $("#confirm-overlay");
      const box = $("#confirm-modal");
      box.innerHTML = `
        <div class="modal-head">
          <h2>${esc(title)}</h2>
          <button class="icon-btn" data-confirm-cancel aria-label="关闭">${icon("x")}</button>
        </div>
        <div class="modal-body">
          <p style="margin:0;color:var(--text-2);line-height:1.6">${esc(message)}</p>
        </div>
        <div class="modal-foot">
          <button class="btn small" data-confirm-cancel>取消</button>
          <button class="btn small ${danger ? "danger" : "primary"}" data-confirm-ok>${esc(confirmText)}</button>
        </div>`;
      overlay.hidden = false;
    });
  }

  function closeConfirm(result) {
    $("#confirm-overlay").hidden = true;
    const fn = state.confirmResolver;
    state.confirmResolver = null;
    if (fn) fn(result);
  }

  /* ---------- Form Controls Builders ---------- */
  function textField(label, path, value, { placeholder = "", hint = "", mono = false, readonly = false } = {}) {
    return `<label class="field">
      <span class="field-label">${label}</span>
      <input type="text" data-path="${path}" value="${esc(value)}" placeholder="${esc(placeholder)}"${
        mono ? ' style="font-family:var(--mono);font-size:12.5px"' : ""
      }${readonly ? " readonly" : ""} />
      ${hint ? `<span class="field-hint">${hint}</span>` : ""}
    </label>`;
  }

  function numberField(label, path, value, { step = "1", hint = "" } = {}) {
    return `<label class="field">
      <span class="field-label">${label}</span>
      <input type="number" data-path="${path}" value="${esc(value)}" step="${step}" />
      ${hint ? `<span class="field-hint">${hint}</span>` : ""}
    </label>`;
  }

  function selectField(label, path, value, options, { hint = "" } = {}) {
    const items = options
      .map((opt) => {
        const v = typeof opt === "object" ? opt.value : opt;
        const l = typeof opt === "object" ? opt.label : opt || "（不指定）";
        return `<option value="${esc(v)}"${v === (value ?? "") ? " selected" : ""}>${esc(l)}</option>`;
      })
      .join("");
    return `<label class="field">
      <span class="field-label">${label}</span>
      <select data-path="${path}">${items}</select>
      ${hint ? `<span class="field-hint">${hint}</span>` : ""}
    </label>`;
  }

  function textAreaField(label, path, value, { placeholder = "", rows = 6, mono = false, hint = "", count = false } = {}) {
    const len = String(value ?? "").length;
    return `<label class="field">
      <span class="field-label"><span>${label}</span>${
        count ? `<span style="font-weight:400;color:var(--muted);font-family:var(--mono);font-size:11px">${len} 字</span>` : ""
      }</span>
      <textarea data-path="${path}" rows="${rows}" placeholder="${esc(placeholder)}"${
        mono ? ' class="mono"' : ""
      }>${esc(value)}</textarea>
      ${hint ? `<span class="field-hint">${hint}</span>` : ""}
    </label>`;
  }

  function secretField(label, path, value, { placeholder = "", hint = "" } = {}) {
    const id = `sec-${path.replace(/[^a-zA-Z0-9_-]/g, "_")}`;
    return `<label class="field">
      <span class="field-label">${label}</span>
      <div class="secret-wrap">
        <input type="password" id="${id}" data-path="${path}" value="${esc(value)}" placeholder="${esc(placeholder)}" autocomplete="off" />
        <div class="secret-actions">
          <button type="button" class="icon-btn tiny" data-toggle-secret="${id}" title="显示/隐藏">${icon("eye")}</button>
          <button type="button" class="icon-btn tiny" data-copy-input="${id}" title="复制">${icon("copy")}</button>
        </div>
      </div>
      ${hint ? `<span class="field-hint">${hint}</span>` : ""}
    </label>`;
  }

  function switchField(label, path, checked, { option = "", ok = false } = {}) {
    const extra = option ? ` data-value="${esc(option)}"` : "";
    return `<label class="switch${ok ? " ok" : ""}">
      <input type="checkbox" data-path="${path}"${extra}${checked ? " checked" : ""} />
      <span>${label}</span>
    </label>`;
  }

  function headersEditor(path, headers, { secretValues = true } = {}) {
    const list = headers ?? [];
    const rows = list
      .map((h, i) => {
        const valId = `hdr-${path.replace(/[^a-zA-Z0-9_-]/g, "_")}-${i}`;
        return `<div class="kv-row">
          <input type="text" data-path="${path}.${i}.name" value="${esc(h.name)}" placeholder="Header 名称（如 Authorization）" style="font-family:var(--mono);font-size:12px" />
          ${
            secretValues
              ? `<div class="secret-wrap">
                   <input type="password" id="${valId}" data-path="${path}.${i}.value" value="${esc(h.value)}" placeholder="Header 值" autocomplete="off" />
                   <div class="secret-actions">
                     <button type="button" class="icon-btn tiny" data-toggle-secret="${valId}" title="显示/隐藏">${icon("eye")}</button>
                   </div>
                 </div>`
              : `<input type="text" data-path="${path}.${i}.value" value="${esc(h.value)}" placeholder="Header 值" style="font-family:var(--mono);font-size:12px" />`
          }
          <button type="button" class="icon-btn danger" data-remove="${path}.${i}" title="移除">${icon("trash")}</button>
        </div>`;
      })
      .join("");
    return `<div class="section-block">
      <div class="section-head">
        <h3>自定义请求头 <span style="font-weight:400">(${list.length})</span></h3>
        <button type="button" class="btn xs" data-add-header="${path}">${icon("plus")} 添加请求头</button>
      </div>
      ${rows || '<div class="field-hint">暂无自定义请求头</div>'}
    </div>`;
  }

  /* ---------- Model Lookup Helpers ---------- */
  function allModelOptions() {
    const list = [];
    for (const p of state.config.providers ?? []) {
      for (const m of p.models ?? []) {
        list.push({
          providerKey: p.key,
          modelKey: m.key,
          ref: `${p.key}/${m.key}`,
          label: `${p.name || p.key} / ${m.displayName || m.modelId || m.key}`,
          model: m,
          provider: p,
        });
      }
    }
    return list;
  }

  function findModelDisplay(providerKey, modelKey) {
    if (!providerKey || !modelKey) return null;
    const p = (state.config.providers ?? []).find((x) => x.key === providerKey);
    const m = (p?.models ?? []).find((x) => x.key === modelKey);
    if (!p || !m) return `${providerKey} / ${modelKey}`;
    return `${p.name || p.key} / ${m.displayName || m.modelId || m.key}`;
  }

  function distributedSkillEntry(name) {
    return (state.config.skills ?? []).find((s) => s.name === name) ?? null;
  }

  function activeDistributedSkillCount() {
    return (state.config.skills ?? []).filter((s) => s.enabled !== false).length;
  }

  /* ==========================================================================
     VIEWS
     ========================================================================== */

  function renderOverview() {
    const cfg = state.config;
    const st = state.status;
    const totalModels = (cfg.providers ?? []).reduce((acc, p) => acc + (p.models ?? []).length, 0);
    const allowlistMcp = (cfg.mcpServers ?? []).filter((m) => Array.isArray(m.enabledTools)).length;
    const distSkills = activeDistributedSkillCount();
    const expiredUsers = state.users.filter((u) => u.expired).length;
    const soonUsers = st?.expiringSoonUserCount ?? 0;

    const failCount = st?.globalFailureCount ?? 0;
    const failLimit = st?.globalFailureLimit ?? 1000;
    const failPct = Math.min(100, Math.round((failCount / Math.max(1, failLimit)) * 100));
    const failTone = failPct >= 75 ? "err" : failPct >= 40 ? "warn" : "";

    const filteredLogs = (state.logs ?? []).filter((entry) => {
      if (state.logFilter === "client") return entry.kind === "client" || String(entry.path ?? "").startsWith("/rikkahub.json") || String(entry.path ?? "").startsWith("/skills/");
      if (state.logFilter === "admin") return entry.kind === "admin";
      if (state.logFilter === "error") return (entry.status ?? 200) >= 400 || entry.level === "error";
      return true;
    });

    const userMap = new Map(state.users.map((u) => [u.code, u.name]));

    const assistantPipeline = (cfg.assistants ?? [])
      .map((a) => {
        const modelText = findModelDisplay(a.providerKey, a.modelKey) || "沿用默认模型";
        const ws = (cfg.workspaces ?? []).find((w) => w.key === a.workspaceKey) ?? (cfg.workspaces ?? []).find((w) => w.enabled !== false);
        const mcps = (a.mcpServerKeys ?? []).length;
        return `<div class="pipeline-item">
          <div class="pipeline-item-main">
            <b>${esc(a.name || a.key)}</b>
            <span>模型：${esc(modelText)} · 工作区：${esc(ws ? ws.name || ws.key : "未绑定")}</span>
          </div>
          <div style="display:flex;gap:5px;flex:none">
            <span class="badge info">${mcps} MCP</span>
            <span class="badge ok">${distSkills} 技能</span>
          </div>
        </div>`;
      })
      .join("");

    return `
      <div class="hero-strip">
        <div class="hero-left">
          <span class="status-dot ok"></span>
          <div class="hero-meta">
            <span>服务正常</span>
            <span>·</span>
            <span>当前发布版本 <strong style="font-family:var(--mono)">v${cfg.version}</strong></span>
            ${st?.uptimeSeconds != null ? `<span>·</span><span>已运行 <strong>${formatUptime(st.uptimeSeconds)}</strong></span>` : ""}
          </div>
        </div>
        <div class="hero-actions">
          <button class="btn small" data-copy-text="${esc(location.origin + "/rikkahub.json")}">${icon("copy")} 复制下发地址</button>
          <button class="btn small" data-action="bump-version">${icon("zap")} 手动推送新版本</button>
        </div>
      </div>

      ${
        state.auth && !state.auth.totpEnabled
          ? `<div class="callout warn" style="margin-bottom:14px;align-items:center">
               ${icon("shield")}
               <div style="flex:1">当前仍在使用初始密码登录。扫码绑定手机验证器（TOTP）后，以后只需输入 6 位动态码，无需再记密码，且旧密码会自动停用。</div>
               <button class="btn small accent" data-open-auth-modal style="flex:none">立即扫码绑定</button>
             </div>`
          : ""
      }

      <div class="kpi-grid">
        <button class="kpi" data-nav="providers">
          <div class="kpi-top"><span>AI 提供商</span>${icon("cpu")}</div>
          <div class="kpi-val">${(cfg.providers ?? []).length}</div>
          <div class="kpi-sub">共 ${totalModels} 个可用模型</div>
        </button>
        <button class="kpi" data-nav="mcp">
          <div class="kpi-top"><span>MCP 服务</span>${icon("plug")}</div>
          <div class="kpi-val">${(cfg.mcpServers ?? []).length}</div>
          <div class="kpi-sub">${allowlistMcp} 个已开启工具白名单</div>
        </button>
        <button class="kpi" data-nav="skills">
          <div class="kpi-top"><span>下发技能</span>${icon("sparkles")}</div>
          <div class="kpi-val">${distSkills} <span style="font-size:13px;font-weight:500;color:var(--muted)">/ ${state.installedSkills.length}</span></div>
          <div class="kpi-sub">仅已下发技能对工作区可见</div>
        </button>
        <button class="kpi" data-nav="workspaces">
          <div class="kpi-top"><span>SSH 工作区</span>${icon("terminal")}</div>
          <div class="kpi-val">${(cfg.workspaces ?? []).length}</div>
          <div class="kpi-sub">${(cfg.workspaces ?? []).filter((w) => w.remoteSkillsDir).length} 个已挂载共享技能</div>
        </button>
        <button class="kpi" data-nav="assistants">
          <div class="kpi-top"><span>默认助手</span>${icon("bot")}</div>
          <div class="kpi-val">${(cfg.assistants ?? []).length}</div>
          <div class="kpi-sub">${(cfg.assistants ?? []).filter((a) => a.locked).length} 个强制同步</div>
        </button>
        <button class="kpi" data-nav="users">
          <div class="kpi-top"><span>用户与识别码</span>${icon("users")}</div>
          <div class="kpi-val">${state.users.length}</div>
          <div class="kpi-sub">${expiredUsers > 0 ? `${expiredUsers} 人已过期` : soonUsers > 0 ? `${soonUsers} 人即将到期` : "全部在有效期内"}</div>
        </button>
      </div>

      <div class="grid-2" style="margin-bottom:14px">
        <div class="panel">
          <div class="panel-head">
            <div class="panel-title">${icon("shield")} 安全与凭据健康</div>
            ${expiredUsers + soonUsers > 0 ? `<button class="btn xs" data-action="renew-all">批量续期</button>` : `<span class="badge ok">健康</span>`}
          </div>
          <div class="panel-body">
            <div class="health-list">
              <div>
                <div class="health-row">
                  <span class="health-label">全局无效试错限流预算（每小时）</span>
                  <strong style="font-family:var(--mono);font-size:12.5px">${failCount} / ${failLimit}</strong>
                </div>
                <div class="progress-track"><div class="progress-fill ${failTone}" style="width:${failPct}%"></div></div>
              </div>
              <div class="health-row">
                <span class="health-label">当前临时封禁来源 IP</span>
                <span class="badge ${(st?.blockedIpCount ?? 0) > 0 ? "warn" : "muted"}">${st?.blockedIpCount ?? 0} 个</span>
              </div>
              <div class="health-row">
                <span class="health-label">识别码有效期状态</span>
                <div style="display:flex;gap:5px">
                  <span class="badge ${expiredUsers > 0 ? "brand" : "ok"}">过期 ${expiredUsers}</span>
                  <span class="badge ${soonUsers > 0 ? "warn" : "muted"}">快到期 ${soonUsers}</span>
                  <span class="badge muted">已作废 ${state.revokedCodes.length}</span>
                </div>
              </div>
            </div>
          </div>
        </div>

        <div class="panel">
          <div class="panel-head">
            <div class="panel-title">${icon("bot")} 助手下发链路全景</div>
            <button class="btn xs ghost" data-nav="assistants">管理助手 ${icon("arrowRight")}</button>
          </div>
          <div class="panel-body">
            <div class="pipeline-list">
              ${assistantPipeline || '<div class="field-hint">尚未配置默认助手</div>'}
            </div>
          </div>
        </div>
      </div>

      <div class="panel">
        <div class="panel-head">
          <div class="panel-title">${icon("activity")} 最近请求与同步动态</div>
          <div class="segmented">
            <button class="${state.logFilter === "all" ? "active" : ""}" data-log-filter="all">全部</button>
            <button class="${state.logFilter === "client" ? "active" : ""}" data-log-filter="client">客户端同步</button>
            <button class="${state.logFilter === "admin" ? "active" : ""}" data-log-filter="admin">后台操作</button>
            <button class="${state.logFilter === "error" ? "active" : ""}" data-log-filter="error">仅异常</button>
          </div>
        </div>
        <div class="table-wrap" style="border:0;border-radius:0;box-shadow:none">
          <table class="data-table">
            <thead>
              <tr>
                <th>时间</th>
                <th>来源</th>
                <th>请求</th>
                <th>状态</th>
                <th>耗时</th>
                <th>IP</th>
              </tr>
            </thead>
            <tbody>
              ${
                filteredLogs.length
                  ? filteredLogs
                      .slice(0, 40)
                      .map((entry) => {
                        if (entry.message) {
                          return `<tr>
                            <td style="font-family:var(--mono);font-size:12px;color:var(--muted)">${esc((entry.time ?? "").slice(11, 19))}</td>
                            <td><span class="badge brand">系统</span></td>
                            <td colspan="4">${esc(entry.message)}</td>
                          </tr>`;
                        }
                        const stCode = Number(entry.status) || 200;
                        const stCls = stCode >= 500 ? "brand" : stCode >= 400 ? "warn" : "ok";
                        const isClient =
                          entry.kind === "client" ||
                          String(entry.path ?? "").startsWith("/rikkahub.json") ||
                          String(entry.path ?? "").startsWith("/skills/");
                        const who = entry.userCode
                          ? `${entry.userCode}${userMap.get(entry.userCode) ? ` (${userMap.get(entry.userCode)})` : ""}`
                          : null;
                        return `<tr>
                          <td style="font-family:var(--mono);font-size:12px;color:var(--muted);white-space:nowrap">${esc((entry.time ?? "").slice(11, 19))}</td>
                          <td>${
                            isClient
                              ? `<span class="badge info">客户端${who ? ` · ${esc(who)}` : ""}</span>`
                              : `<span class="badge muted">管理后台</span>`
                          }</td>
                          <td style="font-family:var(--mono);font-size:12px"><strong style="margin-right:6px">${esc(entry.method)}</strong>${esc(entry.path)}${
                            entry.error ? `<div class="cell-sub" style="color:var(--brand)">${esc(entry.error)}</div>` : ""
                          }</td>
                          <td><span class="badge mono ${stCls}">${stCode}</span></td>
                          <td style="font-family:var(--mono);font-size:12px;color:var(--muted)">${entry.ms != null ? `${entry.ms}ms` : "-"}</td>
                          <td style="font-family:var(--mono);font-size:12px;color:var(--muted)">${esc(entry.ip || "-")}</td>
                        </tr>`;
                      })
                      .join("")
                  : `<tr><td colspan="6" style="text-align:center;color:var(--muted);padding:28px">暂无符合筛选条件的记录</td></tr>`
              }
            </tbody>
          </table>
        </div>
      </div>`;
  }

  function renderProviders() {
    const list = state.config.providers ?? [];
    if (!list.length) {
      return `<div class="empty">
        <div class="empty-ic">${icon("cpu")}</div>
        <h3>还没有配置 AI 提供商</h3>
        <p>添加 OpenAI、Google Gemini 或 Claude 接口并挂载模型，客户端同步后即可直接使用。</p>
        <button class="btn primary small" data-action="add-provider">${icon("plus")} 添加第一个提供商</button>
      </div>`;
    }
    const cards = list
      .map((p, i) => {
        const models = p.models ?? [];
        const modelTags = models
          .slice(0, 8)
          .map((m) => {
            const caps = [
              (m.abilities ?? []).includes("tool") ? "工具" : "",
              (m.abilities ?? []).includes("reasoning") ? "推理" : "",
            ]
              .filter(Boolean)
              .join("·");
            return `<span class="badge mono${m.enabled === false ? " muted" : ""}">${esc(m.displayName || m.modelId || m.key)}${
              caps ? ` <span style="color:var(--muted)">(${caps})</span>` : ""
            }</span>`;
          })
          .join("");
        const more = models.length > 8 ? `<span class="badge muted">+${models.length - 8}</span>` : "";
        return `<div class="entity-card${p.enabled === false ? " disabled-card" : ""}">
          <div class="entity-head">
            <div class="entity-title-wrap">
              <div class="entity-title-row">
                <span class="status-dot ${p.enabled === false ? "" : "ok"}"></span>
                <span class="entity-title">${esc(p.name || "未命名提供商")}</span>
                <span class="badge mono">${esc(p.type || "openai")}</span>
                ${p.locked ? '<span class="badge brand">强制覆盖</span>' : ""}
              </div>
              <div class="entity-sub">${esc(p.baseUrl || "未配置 Base URL")} · key: ${esc(p.key)}</div>
            </div>
          </div>
          <div class="entity-body">
            <div class="entity-tags">${modelTags || '<span class="field-hint">尚未添加模型</span>'}${more}</div>
          </div>
          <div class="entity-foot">
            <div class="entity-foot-left">
              <span>${models.length} 个模型</span>
              <span>·</span>
              <span>${p.apiKey ? "已配置密钥" : "未填密钥"}</span>
              ${(p.customHeaders ?? []).length ? `<span>·</span><span>${p.customHeaders.length} 个请求头</span>` : ""}
            </div>
            <div class="entity-foot-actions">
              <button class="btn xs" data-open-drawer="provider:${i}">${icon("edit")} 编辑</button>
              <button class="icon-btn tiny danger" data-delete-item="providers:${i}" title="删除">${icon("trash")}</button>
            </div>
          </div>
        </div>`;
      })
      .join("");
    return `<div class="entity-grid">${cards}</div>`;
  }

  function renderDefaults() {
    const defaults = state.config.defaults ?? {};
    const options = allModelOptions();
    const slots = [
      { key: "chatModel", title: "默认对话模型", desc: "新建对话与未单独指定模型时使用的主力模型", icon: "bot" },
      { key: "fastModel", title: "快速模型", desc: "用于标题生成、摘要与轻量任务的低延迟模型", icon: "zap" },
      { key: "translateModel", title: "翻译模型", desc: "聊天消息内联翻译与跨语种处理使用的模型", icon: "sliders" },
      { key: "ocrModel", title: "OCR 视觉模型", desc: "客户端内置图片文字识别槽位（使用 OCR MCP 时可留空）", icon: "eye" },
    ];
    const cards = slots
      .map((slot) => {
        const ref = defaults[slot.key];
        const currentVal = ref?.providerKey && ref?.modelKey ? `${ref.providerKey}/${ref.modelKey}` : "";
        const matched = options.find((o) => o.ref === currentVal);
        const selectHtml = `<select data-path="defaults.${slot.key}" data-ref="true">
          <option value="">（保留客户端原有选择）</option>
          ${options
            .map(
              (o) =>
                `<option value="${esc(o.ref)}"${o.ref === currentVal ? " selected" : ""}>${esc(o.label)}</option>`,
            )
            .join("")}
        </select>`;
        const caps = matched
          ? [
              (matched.model.abilities ?? []).includes("tool") ? '<span class="badge ok">工具调用</span>' : "",
              (matched.model.abilities ?? []).includes("reasoning") ? '<span class="badge info">深度推理</span>' : "",
              matched.model.builtInSearch !== false ? '<span class="badge">内置搜索</span>' : "",
            ]
              .filter(Boolean)
              .join("")
          : '<span class="badge muted">未强制指定</span>';
        return `<div class="panel">
          <div class="panel-head">
            <div class="panel-title">${icon(slot.icon)} ${slot.title}</div>
            ${matched ? `<span class="badge mono" title="${esc(matched.model.modelId)}">${esc(matched.model.modelId)}</span>` : ""}
          </div>
          <div class="panel-body">
            <p class="slot-desc">${slot.desc}</p>
            <div class="field">${selectHtml}</div>
            <div class="entity-tags" style="margin-top:11px">${caps}</div>
          </div>
        </div>`;
      })
      .join("");
    const fallbacks = Array.isArray(defaults.fallbackChatModels) ? defaults.fallbackChatModels : [];
    const fallbackRows = fallbacks.length
      ? fallbacks
          .map((ref, idx) => {
            const currentVal = ref?.providerKey && ref?.modelKey ? `${ref.providerKey}/${ref.modelKey}` : "";
            return `<div style="display:flex;gap:8px;align-items:center;margin-bottom:8px">
              <span class="badge mono" style="min-width:28px;justify-content:center">#${idx + 1}</span>
              <select style="flex:1" data-fallback-index="${idx}">
                <option value="">（请选择备用模型）</option>
                ${options
                  .map(
                    (o) =>
                      `<option value="${esc(o.ref)}"${o.ref === currentVal ? " selected" : ""}>${esc(o.label)}</option>`,
                  )
                  .join("")}
              </select>
              <button class="icon-btn tiny danger" data-remove-fallback="${idx}" title="移除">${icon("trash")}</button>
            </div>`;
          })
          .join("")
      : `<p style="margin:0 0 10px;font-size:12px;color:var(--muted)">暂未配置备用模型；主模型遇到 429/5xx/超时/配额耗尽且重试耗尽后，将直接向用户反馈错误。</p>`;
    const fallbackCard = `<div class="panel" style="margin-top:16px">
      <div class="panel-head">
        <div class="panel-title">${icon("zap")} 备用对话模型（故障自动降级）</div>
        <button class="btn xs" data-action="add-fallback-chat-model">${icon("plus")} 添加备用模型</button>
      </div>
      <div class="panel-body">
        <p style="margin:0 0 12px;font-size:12.5px;color:var(--muted)">主对话模型在自动重试耗尽后仍不可用时，客户端会按顺序静默切换到这里的备用模型完成回复，非技术用户无需手动切换。</p>
        ${fallbackRows}
      </div>
    </div>`;
    const th = {
      onDemandTools: true,
      onDemandThreshold: 8,
      codeMode: true,
      contextIndex: true,
      contextIndexThreshold: 16384,
      mcpToolIdleTimeoutSeconds: 120,
      mcpToolMaxTimeoutSeconds: 1800,
      ...(state.config.toolHarness ?? {}),
    };
    const harnessCard = `<div class="panel" style="margin-top:16px">
      <div class="panel-head">
        <div class="panel-title">${icon("wrench")} 工具调度策略（Agent Harness）</div>
        <span class="badge ${th.onDemandTools || th.codeMode || th.contextIndex ? "ok" : "muted"}">全局下发</span>
      </div>
      <div class="panel-body">
        <p style="margin:0 0 14px;font-size:12.5px;color:var(--muted)">控制客户端的按需加载工具与工作区代码模式；客户端不暴露独立配置页，由此处统一下发管理。</p>
        <div class="grid-2">
          <div class="field">
            <label class="switch ok" style="margin-bottom:8px">
              <input type="checkbox" data-path="toolHarness.onDemandTools"${th.onDemandTools ? " checked" : ""} />
              <span>启用按需加载 MCP 工具</span>
            </label>
            <p style="margin:0 0 10px;font-size:12px;color:var(--muted)">可用 MCP 工具数达到阈值时，改由固定元工具 <code>search_tools</code> / <code>call_tool</code> 按需检索 Schema 并调用，全程不改 <code>tools</code> 列表以保持 Prompt Cache。</p>
            ${
              th.onDemandTools
                ? `<div class="field-label"><span>触发阈值（MCP 工具数）</span><span style="font-size:11.5px;color:var(--muted)">0 表示只要有 MCP 工具即启用</span></div>
                   <input type="number" min="0" max="10000" step="1" data-path="toolHarness.onDemandThreshold" value="${esc(th.onDemandThreshold)}" />`
                : ""
            }
          </div>
          <div class="field">
            <label class="switch ok" style="margin-bottom:8px">
              <input type="checkbox" data-path="toolHarness.codeMode"${th.codeMode ? " checked" : ""} />
              <span>启用工作区代码模式（code_execute）</span>
            </label>
            <p style="margin:0;font-size:12px;color:var(--muted)">助手绑定就绪的工作区（本地 PRoot 或远程 SSH）时注入 <code>code_execute</code>，允许模型在工作区内运行 Python / Node.js 脚本批量编排 MCP 与非交互内置工具，将中间数据消化在沙箱内。</p>
          </div>
          <div class="field">
            <label class="switch ok" style="margin-bottom:8px">
              <input type="checkbox" data-path="toolHarness.contextIndex"${th.contextIndex ? " checked" : ""} />
              <span>大工具输出进索引（context_search）</span>
            </label>
            <p style="margin:0 0 10px;font-size:12px;color:var(--muted)">超过阈值的工具输出完整写入会话级全文索引，上下文里只放大纲和与提问最相关的几段，模型需要时用 <code>context_search</code> / <code>context_read</code> 取回其余部分；完整副本同时保存在工作区里，供 <code>code_execute</code> 和 shell 直接读取。</p>
            ${
              th.contextIndex
                ? `<div class="field-label"><span>触发阈值（字符数）</span><span style="font-size:11.5px;color:var(--muted)">2048-262144，默认 16384</span></div>
                   <input type="number" min="2048" max="262144" step="1024" data-path="toolHarness.contextIndexThreshold" value="${esc(th.contextIndexThreshold)}" />`
                : ""
            }
          </div>
          <div class="field">
            <div class="field-label"><span>MCP 工具调用空闲超时（秒）</span><span style="font-size:11.5px;color:var(--muted)">10-3600，默认 120</span></div>
            <input type="number" min="10" max="3600" step="10" data-path="toolHarness.mcpToolIdleTimeoutSeconds" value="${esc(th.mcpToolIdleTimeoutSeconds)}" />
            <p style="margin:6px 0 10px;font-size:12px;color:var(--muted)">连续这么久没有收到服务器的进度通知（<code>notifications/progress</code>）就取消调用；服务器每发一次进度就重新计时，用户填写 elicitation 表单时暂停计时。</p>
            <div class="field-label"><span>单次调用总时长上限（秒）</span><span style="font-size:11.5px;color:var(--muted)">不小于空闲超时，最大 86400，默认 1800</span></div>
            <input type="number" min="10" max="86400" step="60" data-path="toolHarness.mcpToolMaxTimeoutSeconds" value="${esc(th.mcpToolMaxTimeoutSeconds)}" />
          </div>
        </div>
      </div>
    </div>`;
    return `<div class="grid-2">${cards}</div>${fallbackCard}${harnessCard}`;
  }

  function renderMcp() {
    const list = state.config.mcpServers ?? [];
    if (!list.length) {
      return `<div class="empty">
        <div class="empty-ic">${icon("plug")}</div>
        <h3>还没有配置 MCP 服务</h3>
        <p>接入 SSE 或 Streamable HTTP MCP 服务，并可通过白名单精准控制暴露给 AI 的工具集合。</p>
        <button class="btn primary small" data-action="add-mcp">${icon("plus")} 添加第一个 MCP 服务</button>
      </div>`;
    }
    const cards = list
      .map((m, i) => {
        const allowlist = Array.isArray(m.enabledTools);
        const fetched = state.mcpFetchedTools[m.key];
        const testRes = state.mcpTestResults[m.key];
        const isTesting = state.mcpTestingKey === m.key;
        const boundAssistants = (state.config.assistants ?? [])
          .filter((a) => (a.mcpServerKeys ?? []).includes(m.key))
          .map((a) => a.name || a.key);
        const toolBadge = allowlist
          ? `<span class="badge ok">${icon("wrench")} 白名单 ${m.enabledTools.length}${fetched ? ` / ${fetched.length}` : ""} 工具</span>`
          : `<span class="badge">全部工具${fetched ? ` (${fetched.length})` : ""}</span>`;
        const probeBadge = testRes
          ? testRes.ok
            ? `<span class="badge ok">连通 ${testRes.ms}ms${testRes.usedUserFallback ? " · 用户密钥" : ""}</span>`
            : `<span class="badge brand" title="${esc(testRes.error)}">异常</span>`
          : "";
        return `<div class="entity-card${m.enabled === false ? " disabled-card" : ""}">
          <div class="entity-head">
            <div class="entity-title-wrap">
              <div class="entity-title-row">
                <span class="status-dot ${m.enabled === false ? "" : "ok"}"></span>
                <span class="entity-title">${esc(m.name || "未命名 MCP")}</span>
                <span class="badge mono">${esc(m.type || "streamable_http")}</span>
                ${m.locked ? '<span class="badge brand">强制覆盖</span>' : ""}
              </div>
              <div class="entity-sub">${esc(m.url || "未填写地址")} · key: ${esc(m.key)}</div>
            </div>
          </div>
          <div class="entity-body">
            <div class="entity-tags">
              ${toolBadge}
              ${probeBadge}
              ${
                boundAssistants.length
                  ? `<span class="badge info">已绑定：${esc(boundAssistants.join("、"))}</span>`
                  : '<span class="badge muted">暂未绑定助手</span>'
              }
            </div>
          </div>
          <div class="entity-foot">
            <div class="entity-foot-left">
              <span>${(m.headers ?? []).length ? `${m.headers.length} 个全局头` : "按用户覆盖或无鉴权头"}</span>
            </div>
            <div class="entity-foot-actions">
              <button class="btn xs" data-test-mcp="${i}"${isTesting ? " disabled" : ""}>${icon("play")} ${isTesting ? "测试中…" : "测试"}</button>
              <button class="btn xs" data-open-drawer="mcp:${i}:tools">${icon("wrench")} 工具权限</button>
              <button class="btn xs" data-open-drawer="mcp:${i}:general">${icon("edit")} 编辑</button>
              <button class="icon-btn tiny danger" data-delete-item="mcpServers:${i}" title="删除">${icon("trash")}</button>
            </div>
          </div>
        </div>`;
      })
      .join("");
    return `<div class="entity-grid">${cards}</div>`;
  }

  function renderSkills() {
    const all = state.installedSkills ?? [];
    const distCount = activeDistributedSkillCount();
    const q = state.skillSearch.trim().toLowerCase();
    const filtered = all.filter((s) => {
      const dist = distributedSkillEntry(s.name);
      const isDist = Boolean(dist && dist.enabled !== false);
      if (state.skillFilter === "distributed" && !isDist) return false;
      if (state.skillFilter === "local" && isDist) return false;
      if (!q) return true;
      const src = s.source?.type === "github" ? `${s.source.owner}/${s.source.repo}` : s.source?.filename ?? "";
      return (
        s.name.toLowerCase().includes(q) ||
        String(s.description ?? "").toLowerCase().includes(q) ||
        src.toLowerCase().includes(q)
      );
    });

    const githubCount = all.filter((s) => s.source?.type === "github").length;

    const toolbar = `<div class="toolbar">
      <div class="toolbar-left">
        <div class="search-box">
          <span class="search-ic">${icon("search")}</span>
          <input type="search" id="skill-search-input" value="${esc(state.skillSearch)}" placeholder="搜索技能名、描述或来源…" />
        </div>
        <div class="segmented">
          <button class="${state.skillFilter === "all" ? "active" : ""}" data-skill-filter="all">全部 (${all.length})</button>
          <button class="${state.skillFilter === "distributed" ? "active" : ""}" data-skill-filter="distributed">已下发 (${distCount})</button>
          <button class="${state.skillFilter === "local" ? "active" : ""}" data-skill-filter="local">未下发 (${Math.max(0, all.length - distCount)})</button>
        </div>
      </div>
      <div class="toolbar-right">
        ${
          githubCount > 0
            ? `<button class="btn small" data-action="update-all-skills"${state.skillUpdatingAll ? " disabled" : ""}>${icon("refresh", state.skillUpdatingAll ? "spin" : "")} ${state.skillUpdatingAll ? "批量更新中…" : "检查全部更新"}</button>`
            : ""
        }
      </div>
    </div>`;

    if (!all.length) {
      return `${toolbar}<div class="empty">
        <div class="empty-ic">${icon("sparkles")}</div>
        <h3>技能库还是空的</h3>
        <p>支持直接粘贴 GitHub 多技能仓库链接（如 https://github.com/anthropics/skills）或上传本地 .zip / SKILL.md。</p>
        <button class="btn primary small" data-action="open-skill-import">${icon("download")} 导入第一个技能</button>
      </div>`;
    }

    const rows = filtered.length
      ? filtered
          .map((s) => {
            const dist = distributedSkillEntry(s.name);
            const isDist = Boolean(dist && dist.enabled !== false);
            const isLocked = dist ? dist.locked !== false : true;
            const srcText =
              s.source?.type === "github"
                ? `${s.source.owner}/${s.source.repo}`
                : s.source?.filename || "本地上传";
            const updating = state.skillUpdatingName === s.name;
            return `<tr>
              <td>
                <div style="display:flex;align-items:center;gap:7px">
                  <span class="status-dot ${isDist ? "ok" : ""}"></span>
                  <span class="cell-primary" style="font-family:var(--mono);font-size:12.5px">${esc(s.name)}</span>
                </div>
                <div class="cell-sub cell-clamp">${esc(s.description || "无描述")}</div>
              </td>
              <td>
                <span class="badge mono">${esc(srcText)}</span>
                ${s.updatedAt ? `<div class="cell-sub">${esc(s.updatedAt.slice(0, 10))}</div>` : ""}
              </td>
              <td style="white-space:nowrap;color:var(--text-2);font-size:12px">
                <div>${s.fileCount} 文件</div>
                <div class="cell-sub">${formatBytes(s.size)}</div>
              </td>
              <td style="white-space:nowrap">
                <div style="display:flex;align-items:center;gap:8px">
                  <label class="switch ok" title="勾选后下发给客户端并挂载到只读共享技能目录">
                    <input type="checkbox" data-skill-distribute="${esc(s.name)}"${isDist ? " checked" : ""} />
                    <span style="font-size:12px;color:${isDist ? "var(--ok)" : "var(--muted)"}">${isDist ? "已下发" : "未下发"}</span>
                  </label>
                  ${
                    isDist
                      ? `<button class="btn xs ghost" data-skill-toggle-lock="${esc(s.name)}" title="${isLocked ? "强制覆盖客户端同名技能（点击切换）" : "不覆盖客户端同名技能（点击切换）"}">${
                          isLocked ? `${icon("lock")} 强制` : `${icon("unlock")} 宽松`
                        }</button>`
                      : ""
                  }
                </div>
              </td>
              <td>
                <div class="td-actions">
                  <button class="btn xs ghost" data-open-drawer="skill:${esc(s.name)}" title="阅读 SKILL.md">${icon("file")} 内容</button>
                  ${
                    s.source?.type === "github"
                      ? `<button class="icon-btn tiny" data-skill-update="${esc(s.name)}" title="从 GitHub 更新"${updating ? " disabled" : ""}>${icon("refresh", updating ? "spin" : "")}</button>`
                      : ""
                  }
                  <button class="icon-btn tiny danger" data-skill-delete="${esc(s.name)}" title="删除技能">${icon("trash")}</button>
                </div>
              </td>
            </tr>`;
          })
          .join("")
      : `<tr><td colspan="5" style="text-align:center;color:var(--muted);padding:32px">没有匹配的技能</td></tr>`;

    return `${toolbar}
      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>技能</th>
              <th>来源</th>
              <th>规模</th>
              <th>下发控制</th>
              <th style="text-align:right">操作</th>
            </tr>
          </thead>
          <tbody>${rows}</tbody>
        </table>
      </div>`;
  }

  function renderWorkspaces() {
    const list = state.config.workspaces ?? [];
    if (!list.length) {
      return `<div class="empty">
        <div class="empty-ic">${icon("terminal")}</div>
        <h3>还没有配置 SSH 工作区</h3>
        <p>配置一台 Linux 主机与根目录，服务端会自动按用户识别码隔离目录，并挂载只读共享技能库。</p>
        <button class="btn primary small" data-action="add-workspace">${icon("plus")} 添加第一个工作区</button>
      </div>`;
    }
    const cards = list
      .map((w, i) => {
        const authLabel = w.authType === "private_key" ? "SSH 私钥" : "密码认证";
        const sampleDir = resolveUserDir(w, { code: "292673", name: "alice" });
        return `<div class="entity-card${w.enabled === false ? " disabled-card" : ""}">
          <div class="entity-head">
            <div class="entity-title-wrap">
              <div class="entity-title-row">
                <span class="status-dot ${w.enabled === false ? "" : "ok"}"></span>
                <span class="entity-title">${esc(w.name || "未命名工作区")}</span>
                <span class="badge mono">${esc(w.username || "-")}@${esc(w.host || "-")}:${w.port ?? 22}</span>
                ${w.locked ? '<span class="badge brand">强制覆盖</span>' : ""}
              </div>
              <div class="entity-sub">目录模板：${esc(sampleDir)} · key: ${esc(w.key)}</div>
            </div>
          </div>
          <div class="entity-body">
            <div class="entity-tags">
              <span class="badge">${authLabel}</span>
              ${w.hostKey?.key ? '<span class="badge ok">已固定主机公钥</span>' : '<span class="badge warn">未填主机公钥</span>'}
              ${w.remoteSkillsDir ? `<span class="badge info">共享技能：${esc(w.remoteSkillsDir)}</span>` : '<span class="badge muted">未挂载共享技能</span>'}
              ${w.jumpHost ? '<span class="badge">经跳板机</span>' : ""}
            </div>
          </div>
          <div class="entity-foot">
            <div class="entity-foot-left">
              <span>根目录：<code>${esc(w.remoteRoot || "/")}</code></span>
            </div>
            <div class="entity-foot-actions">
              <button class="btn xs" data-open-drawer="workspace:${i}">${icon("edit")} 编辑</button>
              <button class="icon-btn tiny danger" data-delete-item="workspaces:${i}" title="删除">${icon("trash")}</button>
            </div>
          </div>
        </div>`;
      })
      .join("");
    return `<div class="entity-grid">${cards}</div>`;
  }

  function renderAssistants() {
    const list = state.config.assistants ?? [];
    if (!list.length) {
      return `<div class="empty">
        <div class="empty-ic">${icon("bot")}</div>
        <h3>还没有配置默认助手</h3>
        <p>默认助手会随配置同步到每位用户的客户端，统一管理提示词、模型、MCP 与工作区。</p>
        <button class="btn primary small" data-action="add-assistant">${icon("plus")} 添加第一个助手</button>
      </div>`;
    }
    const mcpMap = new Map((state.config.mcpServers ?? []).map((m) => [m.key, m]));
    const wsList = state.config.workspaces ?? [];
    const distSkills = activeDistributedSkillCount();

    const cards = list
      .map((a, i) => {
        const modelText = findModelDisplay(a.providerKey, a.modelKey) || "沿用默认对话模型";
        const ws = wsList.find((w) => w.key === a.workspaceKey) ?? wsList.find((w) => w.enabled !== false);
        const mcpBadges = (a.mcpServerKeys ?? [])
          .map((k) => {
            const m = mcpMap.get(k);
            const wl = m && Array.isArray(m.enabledTools) ? ` (${m.enabledTools.length})` : "";
            return `<span class="badge info">${esc((m?.name || k) + wl)}</span>`;
          })
          .join("");
        return `<div class="entity-card">
          <div class="entity-head">
            <div class="entity-title-wrap">
              <div class="entity-title-row">
                <span class="entity-title">${esc(a.name || "未命名助手")}</span>
                ${a.locked ? '<span class="badge brand">强制覆盖</span>' : ""}
              </div>
              <div class="entity-sub">模型：${esc(modelText)} · 工作区：${esc(ws ? ws.name || ws.key : "未绑定")}</div>
            </div>
          </div>
          <div class="entity-body">
            <p class="entity-desc">${esc(a.systemPrompt ? a.systemPrompt.trim() : "未设置自定义系统提示词，使用应用默认提示词。")}</p>
            <div class="entity-tags">
              ${mcpBadges || '<span class="badge muted">未绑定 MCP</span>'}
              <span class="badge ok">自动启用 ${distSkills} 个下发技能</span>
              ${a.enableWebSearch !== false ? '<span class="badge">网页搜索</span>' : ""}
            </div>
          </div>
          <div class="entity-foot">
            <div class="entity-foot-left">
              <span>key: <code>${esc(a.key)}</code></span>
              ${a.systemPrompt ? `<span>·</span><span>提示词 ${a.systemPrompt.length} 字</span>` : ""}
            </div>
            <div class="entity-foot-actions">
              <button class="btn xs" data-open-drawer="assistant:${i}">${icon("edit")} 编辑</button>
              <button class="icon-btn tiny danger" data-delete-item="assistants:${i}" title="删除">${icon("trash")}</button>
            </div>
          </div>
        </div>`;
      })
      .join("");
    return `<div class="entity-grid">${cards}</div>`;
  }

  function expiryBadge(user) {
    if (!user.expiresAt) return '<span class="badge muted">未设有效期</span>';
    const remain = new Date(user.expiresAt).getTime() - Date.now();
    if (remain <= 0) return '<span class="badge brand">已过期</span>';
    const days = Math.ceil(remain / 86400000);
    if (days <= 14) return `<span class="badge warn">${days} 天后过期</span>`;
    return `<span class="badge ok">${days} 天</span>`;
  }

  function renderUsers() {
    const q = state.userSearch.trim().toLowerCase();
    const filtered = state.users.filter((u) => {
      if (!q) return true;
      return String(u.code).includes(q) || String(u.name ?? "").toLowerCase().includes(q);
    });
    const expiredCount = state.users.filter((u) => u.expired).length;
    const primaryWs = (state.config.workspaces ?? []).find((w) => w.enabled !== false) ?? (state.config.workspaces ?? [])[0];

    const toolbar = `<div class="toolbar">
      <div class="toolbar-left">
        <div class="search-box">
          <span class="search-ic">${icon("search")}</span>
          <input type="search" id="user-search-input" value="${esc(state.userSearch)}" placeholder="搜索姓名或 6 位识别码…" />
        </div>
        <span class="badge ${expiredCount > 0 ? "brand" : "ok"}">过期 ${expiredCount}</span>
        ${
          state.revokedCodes.length
            ? `<button class="btn xs ghost" data-action="show-revoked">已作废码 (${state.revokedCodes.length})</button>`
            : ""
        }
      </div>
      <div class="toolbar-right">
        <button class="btn small" data-action="renew-all">${icon("clock")} 全部续期</button>
      </div>
    </div>`;

    if (!state.users.length) {
      return `${toolbar}<div class="empty">
        <div class="empty-ic">${icon("users")}</div>
        <h3>还没有签发任何用户</h3>
        <p>点击「新增用户」生成 6 位专属识别码，并按需配置每个人的专属 MCP 密钥与 SSH 凭据。</p>
        <button class="btn primary small" data-action="open-new-user">${icon("plus")} 新增第一个用户</button>
      </div>`;
    }

    const rows = filtered.length
      ? filtered
          .map((u) => {
            const idx = state.users.indexOf(u);
            const link = `${location.origin}/rikkahub.json?user=${u.code}`;
            const mcpOvrCount = Object.values(u.overrides?.mcpServers ?? {}).filter(
              (v) => Array.isArray(v?.headers) && v.headers.length > 0,
            ).length;
            const wsOvrCount = Object.values(u.overrides?.workspaces ?? {}).filter(
              (v) => v && Object.values(v).some((val) => typeof val === "string" && val.length > 0),
            ).length;
            const ovrTags = [
              mcpOvrCount ? `<span class="badge info">${mcpOvrCount} 个 MCP 密钥</span>` : "",
              wsOvrCount ? `<span class="badge">${wsOvrCount} 个 SSH 凭据</span>` : "",
            ]
              .filter(Boolean)
              .join(" ");
            const dirText = primaryWs ? resolveUserDir(primaryWs, u) : "-";
            return `<tr>
              <td><span class="code-pill">${esc(u.code)}</span></td>
              <td>
                <div class="cell-primary">${esc(u.name || "未命名用户")}</div>
                <div class="cell-sub" style="font-family:var(--mono);font-size:11px">个人版本 +${u.version || 0}</div>
              </td>
              <td>${ovrTags || '<span class="badge muted">沿用基础配置</span>'}</td>
              <td style="font-family:var(--mono);font-size:12px;color:var(--text-2)">${esc(dirText)}</td>
              <td>${expiryBadge(u)}</td>
              <td>
                <div style="font-size:12.5px">${formatRelativeTime(u.lastUsedAt)}</div>
                ${u.lastIp ? `<div class="cell-sub" style="font-family:var(--mono);font-size:11px">${esc(u.lastIp)}</div>` : ""}
              </td>
              <td>
                <div class="td-actions">
                  <button class="icon-btn tiny" data-copy-text="${esc(link)}" data-copy-msg="已复制用户 ${esc(u.code)} 专属链接" title="复制专属链接">${icon("copy")}</button>
                  <button class="btn xs" data-open-drawer="user:${idx}:config">${icon("edit")} 配置</button>
                  <button class="btn xs ghost" data-open-drawer="user:${idx}:preview" title="预览实际下发的合并配置">${icon("code")} 预览</button>
                  <button class="icon-btn tiny" data-renew-user="${esc(u.code)}" title="手动续期">${icon("clock")}</button>
                  <button class="icon-btn tiny danger" data-delete-user="${esc(u.code)}" title="删除并作废识别码">${icon("trash")}</button>
                </div>
              </td>
            </tr>`;
          })
          .join("")
      : `<tr><td colspan="7" style="text-align:center;color:var(--muted);padding:32px">没有匹配的用户</td></tr>`;

    return `${toolbar}
      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>识别码</th>
              <th>用户</th>
              <th>专属覆盖</th>
              <th>远程工作区目录</th>
              <th>有效期</th>
              <th>最近同步</th>
              <th style="text-align:right">操作</th>
            </tr>
          </thead>
          <tbody>${rows}</tbody>
        </table>
      </div>`;
  }

  /* ==========================================================================
     DRAWERS (Detail Editors & Viewers)
     ========================================================================== */

  function renderDrawer() {
    const overlay = $("#drawer-overlay");
    const container = $("#drawer");
    if (!state.drawer) {
      overlay.hidden = true;
      container.innerHTML = "";
      return;
    }

    // Preserve scroll positions across re-renders
    const prevBodyScroll = container.querySelector(".drawer-body")?.scrollTop ?? 0;
    const prevListScroll = container.querySelector(".tool-list")?.scrollTop ?? 0;

    let html = "";
    const d = state.drawer;
    if (d.type === "provider") html = buildProviderDrawer(d.index);
    else if (d.type === "mcp") html = buildMcpDrawer(d.index, d.tab || "general");
    else if (d.type === "workspace") html = buildWorkspaceDrawer(d.index);
    else if (d.type === "assistant") html = buildAssistantDrawer(d.index);
    else if (d.type === "user") html = buildUserDrawer(d.index, d.tab || "config");
    else if (d.type === "skill") html = buildSkillPreviewDrawer(d.name);

    if (!html) {
      state.drawer = null;
      overlay.hidden = true;
      container.innerHTML = "";
      return;
    }

    container.innerHTML = html;
    overlay.hidden = false;

    const newBody = container.querySelector(".drawer-body");
    if (newBody) newBody.scrollTop = prevBodyScroll;
    const newList = container.querySelector(".tool-list");
    if (newList) newList.scrollTop = prevListScroll;
  }

  function buildProviderDrawer(index) {
    const p = state.config.providers?.[index];
    if (!p) return "";
    const path = `providers.${index}`;
    const modelsHtml = (p.models ?? [])
      .map(
        (m, mi) => `<div class="model-row">
          <div class="model-row-top">
            ${textField("标识 key", `${path}.models.${mi}.key`, m.key, { mono: true })}
            ${textField("模型 ID", `${path}.models.${mi}.modelId`, m.modelId, { placeholder: "如 gpt-4.1", mono: true })}
            ${textField("显示名称", `${path}.models.${mi}.displayName`, m.displayName, { placeholder: "界面展示名" })}
            <button type="button" class="icon-btn danger" data-remove="${path}.models.${mi}" title="移除模型">${icon("trash")}</button>
          </div>
          <div class="model-row-switches">
            ${switchField("启用", `${path}.models.${mi}.enabled`, m.enabled !== false, { ok: true })}
            ${switchField("工具调用", `${path}.models.${mi}.abilities`, (m.abilities ?? []).includes("tool"), { option: "tool" })}
            ${switchField("深度推理", `${path}.models.${mi}.abilities`, (m.abilities ?? []).includes("reasoning"), { option: "reasoning" })}
            ${switchField("内置搜索", `${path}.models.${mi}.builtInSearch`, m.builtInSearch !== false)}
          </div>
        </div>`,
      )
      .join("");

    return `
      <div class="drawer-head">
        <div class="drawer-title-wrap">
          <h2 class="drawer-title">${esc(p.name || "未命名提供商")} <span class="badge mono">${esc(p.type || "openai")}</span></h2>
          <p class="drawer-sub">修改会暂存在本地，完成后点击「发布变更」统一推送给客户端</p>
        </div>
        <button class="icon-btn" data-close-drawer aria-label="关闭">${icon("x")}</button>
      </div>
      <div class="drawer-body">
        <div class="section-block">
          <div class="section-head"><h3>连接配置</h3></div>
          <div class="form-grid">
            ${textField("名称", `${path}.name`, p.name)}
            ${textField("标识 key", `${path}.key`, p.key, { placeholder: "英文唯一标识", mono: true })}
            ${selectField("协议类型", `${path}.type`, p.type, PROVIDER_TYPES)}
            ${textField("接口地址 Base URL", `${path}.baseUrl`, p.baseUrl, { placeholder: "https://.../v1", mono: true })}
            <div class="span-2">${secretField("API Key", `${path}.apiKey`, p.apiKey, { placeholder: "sk-..." })}</div>
          </div>
          <div style="display:flex;flex-wrap:wrap;gap:16px;margin-top:12px">
            ${switchField("启用此提供商", `${path}.enabled`, p.enabled !== false, { ok: true })}
            ${switchField("强制覆盖客户端本地同名配置", `${path}.locked`, p.locked)}
          </div>
        </div>

        ${headersEditor(`${path}.customHeaders`, p.customHeaders)}

        <div class="section-block">
          <div class="section-head">
            <h3>模型列表 <span style="font-weight:400">(${(p.models ?? []).length})</span></h3>
            <button type="button" class="btn xs primary" data-add-model="${index}">${icon("plus")} 添加模型</button>
          </div>
          ${modelsHtml || '<div class="field-hint">还没有配置任何模型，点击右上角添加</div>'}
        </div>
      </div>
      <div class="drawer-foot">
        <button class="btn small ghost danger" data-delete-item="providers:${index}">${icon("trash")} 删除提供商</button>
        <button class="btn small primary" data-close-drawer>完成</button>
      </div>`;
  }

  function buildMcpDrawer(index, tab) {
    const m = state.config.mcpServers?.[index];
    if (!m) return "";
    const path = `mcpServers.${index}`;
    const allowlist = Array.isArray(m.enabledTools);
    const selectedSet = new Set(allowlist ? m.enabledTools : []);
    const fetched = state.mcpFetchedTools[m.key] ?? [];
    const isFetching = state.mcpFetchingKey === m.key;
    const isTesting = state.mcpTestingKey === m.key;
    const testRes = state.mcpTestResults[m.key];

    // Merge fetched + saved allowlist items
    const mergedTools = [];
    const seen = new Set();
    for (const t of fetched) {
      seen.add(t.name);
      mergedTools.push(t);
    }
    if (allowlist) {
      for (const name of m.enabledTools) {
        if (!seen.has(name)) {
          seen.add(name);
          mergedTools.push({ name, description: "已保存的白名单工具（点击「拉取工具列表」获取最新说明）" });
        }
      }
    }

    const q = state.mcpToolSearch.trim().toLowerCase();
    const visibleTools = mergedTools.filter((t) => {
      const checked = selectedSet.has(t.name);
      if (state.mcpToolFilter === "enabled" && !checked) return false;
      if (state.mcpToolFilter === "disabled" && checked) return false;
      if (!q) return true;
      return t.name.toLowerCase().includes(q) || String(t.description ?? "").toLowerCase().includes(q);
    });

    const generalBody = `
      <div class="section-block">
        <div class="section-head"><h3>连接参数</h3></div>
        <div class="form-grid">
          ${textField("名称", `${path}.name`, m.name)}
          ${textField("标识 key", `${path}.key`, m.key, { placeholder: "英文唯一标识", mono: true })}
          ${selectField("传输协议", `${path}.type`, m.type, MCP_TYPES)}
          ${textField("服务地址 URL", `${path}.url`, m.url, { placeholder: "https://.../mcp", mono: true })}
        </div>
        <div style="display:flex;flex-wrap:wrap;gap:16px;margin-top:12px">
          ${switchField("启用服务", `${path}.enabled`, m.enabled !== false, { ok: true })}
          ${switchField("强制覆盖客户端本地配置", `${path}.locked`, m.locked)}
        </div>
      </div>

      ${headersEditor(`${path}.headers`, m.headers)}

      ${
        testRes
          ? `<div class="section-block">
               <div class="callout ${testRes.ok ? "ok" : "warn"}">
                 ${icon(testRes.ok ? "check" : "alert")}
                 <div>
                   <strong>${testRes.ok ? `连接成功 (${testRes.ms}ms)` : "连接失败"}</strong>：${esc(testRes.ok ? testRes.detail || "OK" : testRes.error || "未知错误")}
                   ${testRes.usedUserFallback ? "（已自动借用用户专属请求头验证）" : ""}
                 </div>
               </div>
             </div>`
          : ""
      }`;

    const toolsBody = `
      <div class="switch-card" style="margin-bottom:14px">
        <div class="switch-card-text">
          <b>启用工具白名单模式</b>
          <span>开启后客户端仅启用下方勾选的工具；未勾选及上游未来新增工具均自动禁用</span>
        </div>
        <label class="switch ok">
          <input type="checkbox" data-mcp-tool-mode="${index}"${allowlist ? " checked" : ""} />
        </label>
      </div>

      <div class="toolbar" style="margin-bottom:10px">
        <div class="toolbar-left" style="min-width:180px">
          <div class="search-box" style="width:210px">
            <span class="search-ic">${icon("search")}</span>
            <input type="search" id="mcp-tool-search-input" value="${esc(state.mcpToolSearch)}" placeholder="过滤工具名或描述…" />
          </div>
          ${
            allowlist
              ? `<div class="segmented">
                   <button class="${state.mcpToolFilter === "all" ? "active" : ""}" data-mcp-tool-filter="all">全部 (${mergedTools.length})</button>
                   <button class="${state.mcpToolFilter === "enabled" ? "active" : ""}" data-mcp-tool-filter="enabled">已选 (${selectedSet.size})</button>
                   <button class="${state.mcpToolFilter === "disabled" ? "active" : ""}" data-mcp-tool-filter="disabled">未选</button>
                 </div>`
              : ""
          }
        </div>
        <div class="toolbar-right">
          <button class="btn xs" data-fetch-mcp-tools="${index}"${isFetching ? " disabled" : ""}>${icon("refresh", isFetching ? "spin" : "")} ${isFetching ? "拉取中…" : "拉取工具列表"}</button>
          ${
            allowlist && visibleTools.length > 0
              ? `<button class="btn xs ghost" data-mcp-tool-select="${index}|all">全选当前</button>
                 <button class="btn xs ghost" data-mcp-tool-select="${index}|none">清空当前</button>`
              : ""
          }
        </div>
      </div>

      ${
        !allowlist
          ? `<div class="callout info" style="margin-bottom:12px">
               ${icon("alert")}
               <div>当前未开启白名单，客户端将启用该 MCP 提供的全部工具${fetched.length ? `（已探测到 ${fetched.length} 个工具）` : ""}。打开上方开关即可按需精细勾选。</div>
             </div>`
          : ""
      }

      ${
        visibleTools.length > 0
          ? `<div class="tool-list">${visibleTools
              .map((t) => {
                const checked = allowlist ? selectedSet.has(t.name) : true;
                return `<label class="tool-item${allowlist && checked ? " checked" : ""}">
                  ${
                    allowlist
                      ? `<input type="checkbox" data-mcp-tool-toggle="${index}|${esc(t.name)}"${checked ? " checked" : ""} />`
                      : `<span class="status-dot ok" style="margin-top:6px"></span>`
                  }
                  <div class="tool-item-body">
                    <div class="tool-item-head"><span class="tool-item-name">${esc(t.name)}</span></div>
                    ${t.description ? `<div class="tool-item-desc">${esc(t.description.slice(0, 220))}${t.description.length > 220 ? "…" : ""}</div>` : ""}
                  </div>
                </label>`;
              })
              .join("")}</div>`
          : `<div class="callout" style="justify-content:center;padding:24px">${
              mergedTools.length > 0
                ? "没有匹配当前搜索条件的工具"
                : "点击「拉取工具列表」实时获取该 MCP 服务暴露的全部工具"
            }</div>`
      }

      ${
        allowlist
          ? `<div class="section-block">
               <div class="section-head"><h3>手动补充工具名</h3><span>服务端暂时离线时也可提前加入白名单</span></div>
               <div style="display:flex;gap:8px">
                 <input type="text" id="mcp-manual-tool-input" placeholder="输入精确的工具名称（如 paddleocr_vl）" style="font-family:var(--mono);font-size:12.5px" />
                 <button type="button" class="btn small" data-mcp-manual-add="${index}">${icon("plus")} 加入</button>
               </div>
             </div>`
          : ""
      }`;

    return `
      <div class="drawer-head">
        <div class="drawer-title-wrap">
          <h2 class="drawer-title">${esc(m.name || "未命名 MCP")} <span class="badge mono">${esc(m.type || "streamable_http")}</span></h2>
          <p class="drawer-sub">${esc(m.url || "尚未填写地址")}</p>
        </div>
        <button class="icon-btn" data-close-drawer aria-label="关闭">${icon("x")}</button>
      </div>
      <div class="drawer-tabs">
        <button class="drawer-tab${tab === "general" ? " active" : ""}" data-drawer-tab="general">连接设置</button>
        <button class="drawer-tab${tab === "tools" ? " active" : ""}" data-drawer-tab="tools">工具权限 ${allowlist ? `(${selectedSet.size})` : "(全部)"}</button>
      </div>
      <div class="drawer-body">${tab === "tools" ? toolsBody : generalBody}</div>
      <div class="drawer-foot">
        <div style="display:flex;gap:6px">
          <button class="btn small" data-test-mcp="${index}"${isTesting ? " disabled" : ""}>${icon("play")} ${isTesting ? "测试中…" : "测试连接"}</button>
          <button class="btn small ghost danger" data-delete-item="mcpServers:${index}">${icon("trash")} 删除</button>
        </div>
        <button class="btn small primary" data-close-drawer>完成</button>
      </div>`;
  }

  function buildWorkspaceDrawer(index) {
    const w = state.config.workspaces?.[index];
    if (!w) return "";
    const path = `workspaces.${index}`;
    const authType = w.authType ?? "private_key";
    const sampleDir = resolveUserDir(w, { code: "292673", name: "alice" });
    const jump = w.jumpHost;

    const jumpHtml = jump
      ? `<div class="form-grid" style="margin-bottom:10px">
           ${textField("跳板机主机", `${path}.jumpHost.host`, jump.host, { mono: true })}
           ${numberField("端口", `${path}.jumpHost.port`, jump.port ?? 22)}
           ${textField("用户名", `${path}.jumpHost.username`, jump.username, { mono: true })}
           ${selectField("认证方式", `${path}.jumpHost.authType`, jump.authType ?? "private_key", SSH_AUTH_TYPES)}
           ${
             (jump.authType ?? "private_key") === "password"
               ? secretField("密码", `${path}.jumpHost.password`, jump.password)
               : secretField("私钥口令（可选）", `${path}.jumpHost.passphrase`, jump.passphrase)
           }
         </div>
         ${
           (jump.authType ?? "private_key") === "private_key"
             ? textAreaField("跳板机私钥", `${path}.jumpHost.privateKey`, jump.privateKey, {
                 placeholder: "-----BEGIN OPENSSH PRIVATE KEY-----",
                 rows: 4,
                 mono: true,
               })
             : ""
         }
         <div class="form-grid" style="margin-top:10px">
           ${textField("跳板机公钥算法", `${path}.jumpHost.hostKey.type`, jump.hostKey?.type, { placeholder: "ssh-ed25519", mono: true })}
           ${textField("跳板机公钥 Base64", `${path}.jumpHost.hostKey.key`, jump.hostKey?.key, { mono: true })}
         </div>
         <div style="margin-top:10px;text-align:right">
           <button type="button" class="btn xs ghost danger" data-remove-jump="${index}">移除跳板机</button>
         </div>`
      : `<div style="display:flex;align-items:center;justify-content:space-between;gap:10px">
           <span class="field-hint" style="margin:0">直连目标主机时无需配置跳板机</span>
           <button type="button" class="btn xs" data-add-jump="${index}">${icon("plus")} 启用跳板机</button>
         </div>`;

    return `
      <div class="drawer-head">
        <div class="drawer-title-wrap">
          <h2 class="drawer-title">${esc(w.name || "未命名工作区")} <span class="badge mono">SSH</span></h2>
          <p class="drawer-sub">${esc(w.username || "-")}@${esc(w.host || "-")}:${w.port ?? 22}</p>
        </div>
        <button class="icon-btn" data-close-drawer aria-label="关闭">${icon("x")}</button>
      </div>
      <div class="drawer-body">
        <div class="section-block">
          <div class="section-head"><h3>基础连接</h3></div>
          <div class="form-grid">
            ${textField("名称", `${path}.name`, w.name)}
            ${textField("标识 key", `${path}.key`, w.key, { mono: true })}
            ${textField("主机地址", `${path}.host`, w.host, { placeholder: "IP 或域名", mono: true })}
            ${numberField("SSH 端口", `${path}.port`, w.port ?? 22)}
            ${textField("登录用户名", `${path}.username`, w.username, { placeholder: "建议使用非 root 隔离用户", mono: true })}
            ${selectField("认证方式", `${path}.authType`, authType, SSH_AUTH_TYPES)}
          </div>
          <div style="margin-top:12px">
            ${
              authType === "password"
                ? secretField("登录密码", `${path}.password`, w.password)
                : `<div class="form-grid">
                     <div class="span-2">${textAreaField("SSH 私钥内容", `${path}.privateKey`, w.privateKey, {
                       placeholder: "-----BEGIN OPENSSH PRIVATE KEY-----",
                       rows: 5,
                       mono: true,
                     })}</div>
                     <div class="span-2">${secretField("私钥口令 Passphrase（无口令请留空）", `${path}.passphrase`, w.passphrase)}</div>
                   </div>`
            }
          </div>
          <div style="display:flex;flex-wrap:wrap;gap:16px;margin-top:12px">
            ${switchField("启用工作区", `${path}.enabled`, w.enabled !== false, { ok: true })}
            ${switchField("强制覆盖客户端配置（同步权限策略与目录）", `${path}.locked`, w.locked)}
          </div>
        </div>

        <div class="section-block">
          <div class="section-head"><h3>目录隔离与共享技能</h3></div>
          <div class="form-grid">
            ${textField("用户根目录 remoteRoot", `${path}.remoteRoot`, w.remoteRoot, { placeholder: "/srv/rikkahub", mono: true })}
            ${selectField("用户子目录命名", `${path}.remoteDirNaming`, w.remoteDirNaming ?? "code", WORKSPACE_DIR_NAMING)}
            <div class="span-2">${textField("只读共享技能目录（同机部署可选）", `${path}.remoteSkillsDir`, w.remoteSkillsDir, {
              placeholder: "/srv/rikkahub-skills/published",
              mono: true,
              hint: "填写服务端 published 只读目录后，SSH 工作区里的 AI 只能看到已勾选下发的技能，看不到未下发技能",
            })}</div>
          </div>
          <div class="callout info" style="margin-top:10px">
            ${icon("folder")}
            <div>
              用户 <code>292673</code> 将分配目录 <code>${esc(sampleDir)}</code>；聊天中上传的文件与图片会自动 SFTP 同步到 <code>${esc(sampleDir)}/uploads/</code> 供工作区和同机 OCR MCP 直接读取。
            </div>
          </div>
        </div>

        <div class="section-block">
          <details class="fold"${w.hostKey?.key ? "" : " open"}>
            <summary><span>主机公钥指纹（免客户端首次确认）</span><span class="badge ${w.hostKey?.key ? "ok" : "muted"}">${w.hostKey?.key ? "已配置" : "可选"}</span></summary>
            <div class="fold-body">
              <div class="form-grid">
                ${textField("算法类型", `${path}.hostKey.type`, w.hostKey?.type, { placeholder: "ssh-ed25519", mono: true })}
                ${textField("公钥 Base64", `${path}.hostKey.key`, w.hostKey?.key, { placeholder: "AAAAC3NzaC1lZDI1NTE5...", mono: true })}
              </div>
            </div>
          </details>
          <details class="fold"${jump ? " open" : ""}>
            <summary><span>SSH 跳板机（Jump Host）</span><span class="badge ${jump ? "info" : "muted"}">${jump ? "已启用" : "直连"}</span></summary>
            <div class="fold-body">${jumpHtml}</div>
          </details>
        </div>
      </div>
      <div class="drawer-foot">
        <button class="btn small ghost danger" data-delete-item="workspaces:${index}">${icon("trash")} 删除工作区</button>
        <button class="btn small primary" data-close-drawer>完成</button>
      </div>`;
  }

  function buildAssistantDrawer(index) {
    const a = state.config.assistants?.[index];
    if (!a) return "";
    const path = `assistants.${index}`;
    const modelOptions = allModelOptions();
    const currentModelRef = a.providerKey && a.modelKey ? `${a.providerKey}/${a.modelKey}` : "";
    const wsOptions = [
      { value: "", label: "（自动绑定第一个启用的工作区）" },
      ...(state.config.workspaces ?? []).map((w) => ({ value: w.key, label: `${w.name || w.key} (${w.host || "-"})` })),
    ];

    const mcpGrid = (state.config.mcpServers ?? [])
      .map((m) => {
        const checked = (a.mcpServerKeys ?? []).includes(m.key);
        const wlText = Array.isArray(m.enabledTools) ? `白名单 ${m.enabledTools.length} 个工具` : "全部工具";
        return `<label class="tool-item${checked ? " checked" : ""}">
          <input type="checkbox" data-path="${path}.mcpServerKeys" data-value="${esc(m.key)}"${checked ? " checked" : ""} />
          <div class="tool-item-body">
            <div class="tool-item-head">
              <strong style="font-size:13px">${esc(m.name || m.key)}</strong>
              <span class="badge mono">${wlText}</span>
            </div>
            <div class="tool-item-desc">${esc(m.url || m.key)}</div>
          </div>
        </label>`;
      })
      .join("");

    return `
      <div class="drawer-head">
        <div class="drawer-title-wrap">
          <h2 class="drawer-title">${esc(a.name || "未命名助手")}</h2>
          <p class="drawer-sub">标识 key: ${esc(a.key)} · 已下发的 ${activeDistributedSkillCount()} 个技能将自动对该助手保持启用</p>
        </div>
        <button class="icon-btn" data-close-drawer aria-label="关闭">${icon("x")}</button>
      </div>
      <div class="drawer-body">
        <div class="section-block">
          <div class="section-head"><h3>基础配置</h3></div>
          <div class="form-grid">
            ${textField("名称", `${path}.name`, a.name)}
            ${textField("标识 key", `${path}.key`, a.key, { mono: true })}
            <label class="field">
              <span class="field-label">绑定模型</span>
              <select data-assistant-model="${index}">
                <option value="">（沿用客户端默认对话模型）</option>
                ${modelOptions
                  .map(
                    (o) =>
                      `<option value="${esc(o.ref)}"${o.ref === currentModelRef ? " selected" : ""}>${esc(o.label)}</option>`,
                  )
                  .join("")}
              </select>
            </label>
            ${selectField("绑定工作区", `${path}.workspaceKey`, a.workspaceKey ?? "", wsOptions)}
          </div>
          <div style="display:flex;flex-wrap:wrap;gap:16px;margin-top:12px">
            ${switchField("强制覆盖本地配置", `${path}.locked`, a.locked)}
            ${switchField("开启内置网页搜索", `${path}.enableWebSearch`, a.enableWebSearch !== false, { ok: true })}
            ${switchField("流式输出", `${path}.streamOutput`, a.streamOutput !== false, { ok: true })}
            ${switchField("允许会话级系统提示词", `${path}.allowConversationSystemPrompt`, a.allowConversationSystemPrompt)}
          </div>
        </div>

        <div class="section-block">
          <div class="section-head">
            <h3>系统提示词</h3>
          </div>
          ${textAreaField("System Prompt", `${path}.systemPrompt`, a.systemPrompt, {
            placeholder: "留空则使用客户端默认系统提示词",
            rows: 11,
            count: true,
          })}
        </div>

        <div class="section-block">
          <div class="section-head">
            <h3>启用的 MCP 服务</h3>
            <span>${(a.mcpServerKeys ?? []).length} / ${(state.config.mcpServers ?? []).length} 已启用</span>
          </div>
          <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(250px,1fr));gap:8px">
            ${mcpGrid || '<div class="field-hint">尚未配置任何 MCP 服务</div>'}
          </div>
        </div>
      </div>
      <div class="drawer-foot">
        <button class="btn small ghost danger" data-delete-item="assistants:${index}">${icon("trash")} 删除助手</button>
        <button class="btn small primary" data-close-drawer>完成</button>
      </div>`;
  }

  function buildUserDrawer(index, tab) {
    const u = state.users?.[index];
    if (!u) return "";
    const path = `users.${index}`;
    const link = `${location.origin}/rikkahub.json?user=${u.code}`;

    const dirsHtml = (state.config.workspaces ?? [])
      .map(
        (w) => `<div class="pipeline-item">
          <div class="pipeline-item-main">
            <b>${esc(w.name || w.key)}</b>
            <span style="font-family:var(--mono)">${esc(resolveUserDir(w, u))}</span>
          </div>
          <button class="icon-btn tiny" data-copy-text="${esc(resolveUserDir(w, u))}" title="复制路径">${icon("copy")}</button>
        </div>`,
      )
      .join("");

    const mcpOvrHtml = (state.config.mcpServers ?? [])
      .map((m) => {
        const headers = u.overrides?.mcpServers?.[m.key]?.headers ?? [];
        const hasOvr = headers.length > 0;
        const rows = headers
          .map((h, hi) => {
            const valId = `umcp-${index}-${m.key}-${hi}`;
            return `<div class="kv-row">
              <input type="text" data-path="${path}.overrides.mcpServers.${m.key}.headers.${hi}.name" value="${esc(h.name)}" placeholder="Header 名称" style="font-family:var(--mono);font-size:12px" />
              <div class="secret-wrap">
                <input type="password" id="${valId}" data-path="${path}.overrides.mcpServers.${m.key}.headers.${hi}.value" value="${esc(h.value)}" placeholder="专属 Token / Key" autocomplete="off" />
                <div class="secret-actions">
                  <button type="button" class="icon-btn tiny" data-toggle-secret="${valId}">${icon("eye")}</button>
                </div>
              </div>
              <button type="button" class="icon-btn danger" data-remove="${path}.overrides.mcpServers.${m.key}.headers.${hi}">${icon("trash")}</button>
            </div>`;
          })
          .join("");
        return `<details class="fold"${hasOvr ? " open" : ""}>
          <summary>
            <span>${esc(m.name || m.key)}</span>
            <span class="badge ${hasOvr ? "info" : "muted"}">${hasOvr ? `${headers.length} 个专属头` : "沿用基础"}</span>
          </summary>
          <div class="fold-body">
            ${!m.locked ? `<div class="callout warn" style="margin-bottom:10px">${icon("alert")}<div>该 MCP 未开启「强制覆盖」，用户专属请求头保存时会被拦截提示。</div></div>` : ""}
            ${rows || '<div class="field-hint" style="margin-bottom:8px">当前沿用基础配置请求头</div>'}
            <button type="button" class="btn xs" data-add-user-header="${index}|${esc(m.key)}">${icon("plus")} 添加专属请求头</button>
          </div>
        </details>`;
      })
      .join("");

    const wsOvrHtml = (state.config.workspaces ?? [])
      .map((w) => {
        const ovr = u.overrides?.workspaces?.[w.key] ?? {};
        const hasOvr = Object.values(ovr).some((v) => typeof v === "string" && v.length > 0);
        return `<details class="fold"${hasOvr ? " open" : ""}>
          <summary>
            <span>${esc(w.name || w.key)}</span>
            <span class="badge ${hasOvr ? "info" : "muted"}">${hasOvr ? "已覆盖凭据" : "沿用基础"}</span>
          </summary>
          <div class="fold-body">
            ${!w.locked ? `<div class="callout warn" style="margin-bottom:10px">${icon("alert")}<div>该工作区未开启「强制覆盖」，专属凭据不会生效。</div></div>` : ""}
            <div class="form-grid">
              ${textField("专属用户名", `${path}.overrides.workspaces.${w.key}.username`, ovr.username, { placeholder: "留空沿用基础", mono: true })}
              ${secretField("专属密码", `${path}.overrides.workspaces.${w.key}.password`, ovr.password)}
              <div class="span-2">${secretField("专属私钥口令", `${path}.overrides.workspaces.${w.key}.passphrase`, ovr.passphrase)}</div>
              <div class="span-2">${textAreaField("专属 SSH 私钥", `${path}.overrides.workspaces.${w.key}.privateKey`, ovr.privateKey, {
                placeholder: "留空沿用基础配置",
                rows: 4,
                mono: true,
              })}</div>
            </div>
          </div>
        </details>`;
      })
      .join("");

    const configBody = `
      <div class="section-block">
        <div class="form-grid">
          ${textField("用户姓名 / 备注", `${path}.name`, u.name, { placeholder: "如 张三" })}
          <label class="field">
            <span class="field-label">专属下发地址</span>
            <div style="display:flex;gap:6px">
              <input type="text" value="${esc(link)}" readonly />
              <button type="button" class="btn small" data-copy-text="${esc(link)}">${icon("copy")}</button>
            </div>
          </label>
        </div>
        <div style="display:flex;flex-wrap:wrap;gap:8px;margin-top:10px">
          ${expiryBadge(u)}
          <span class="badge muted">最近同步：${formatRelativeTime(u.lastUsedAt)}${u.lastIp ? ` (${esc(u.lastIp)})` : ""}</span>
        </div>
      </div>

      ${
        dirsHtml
          ? `<div class="section-block">
               <div class="section-head"><h3>自动分配的远程目录</h3></div>
               <div class="pipeline-list">${dirsHtml}</div>
             </div>`
          : ""
      }

      ${
        mcpOvrHtml
          ? `<div class="section-block">
               <div class="section-head"><h3>专属 MCP 请求头（密钥隔离）</h3></div>
               ${mcpOvrHtml}
             </div>`
          : ""
      }

      ${
        wsOvrHtml
          ? `<div class="section-block">
               <div class="section-head"><h3>专属 SSH 凭据（可选）</h3></div>
               ${wsOvrHtml}
             </div>`
          : ""
      }`;

    const pv = state.userPreviewCache[u.code];
    const previewBody = (() => {
      if (!pv || pv.loading) {
        return `<div class="callout">${icon("refresh", "spin")} 正在加载用户 ${esc(u.code)} 的最终生效配置…</div>`;
      }
      if (pv.error) {
        return `<div class="callout warn">${icon("alert")} 加载失败：${esc(pv.error)}</div>`;
      }
      const jsonText = JSON.stringify(pv.config, null, 2);
      return `
        <div class="toolbar" style="margin-bottom:10px">
          <div class="toolbar-left">
            <span class="badge ${pv.masked ? "ok" : "brand"}">${pv.masked ? "已脱敏敏感字段" : "明文模式（请勿截屏外泄）"}</span>
            <span class="badge mono">合并版本 v${pv.config?.version ?? 0}</span>
          </div>
          <div class="toolbar-right">
            <button class="btn xs" data-user-preview-mask="${esc(u.code)}">${icon(pv.masked ? "eye" : "eyeOff")} ${pv.masked ? "显示明文" : "切换脱敏"}</button>
            <button class="btn xs" data-copy-text="${esc(jsonText)}">${icon("copy")} 复制 JSON</button>
          </div>
        </div>
        <div class="callout info" style="margin-bottom:10px">
          ${icon("alert")}
          <div>此处展示的是服务器上<strong>已保存版本</strong>合并该用户专属覆盖后的真实下发载荷（未发布的新修改请先点击发布）。</div>
        </div>
        <pre class="code-view" style="max-height:calc(100vh - 280px)">${esc(jsonText)}</pre>`;
    })();

    return `
      <div class="drawer-head">
        <div class="drawer-title-wrap">
          <h2 class="drawer-title"><span class="code-pill">${esc(u.code)}</span> ${esc(u.name || "未命名用户")}</h2>
          <p class="drawer-sub">6 位专属识别码 · 到期日：${u.expiresAt ? esc(u.expiresAt.slice(0, 10)) : "未设置"}</p>
        </div>
        <button class="icon-btn" data-close-drawer aria-label="关闭">${icon("x")}</button>
      </div>
      <div class="drawer-tabs">
        <button class="drawer-tab${tab === "config" ? " active" : ""}" data-drawer-tab="config">基础与专属配置</button>
        <button class="drawer-tab${tab === "preview" ? " active" : ""}" data-drawer-tab="preview">最终下发预览</button>
      </div>
      <div class="drawer-body">${tab === "preview" ? previewBody : configBody}</div>
      <div class="drawer-foot">
        <div style="display:flex;gap:6px">
          <button class="btn small" data-renew-user="${esc(u.code)}">${icon("clock")} 续期</button>
          <button class="btn small ghost danger" data-delete-user="${esc(u.code)}">${icon("trash")} 删除并作废</button>
        </div>
        <button class="btn small primary" data-close-drawer>完成</button>
      </div>`;
  }

  function buildSkillPreviewDrawer(name) {
    const meta = state.installedSkills.find((s) => s.name === name);
    const cache = state.skillPreviewCache[name];
    const dist = distributedSkillEntry(name);
    const isDist = Boolean(dist && dist.enabled !== false);
    const srcText =
      meta?.source?.type === "github"
        ? `${meta.source.owner}/${meta.source.repo}${meta.source.subpath ? `/${meta.source.subpath}` : ""}`
        : meta?.source?.filename || "本地上传";

    const body = !cache || cache.loading
      ? `<div class="callout">${icon("refresh", "spin")} 正在读取 SKILL.md 内容…</div>`
      : cache.error
        ? `<div class="callout warn">${icon("alert")} 读取失败：${esc(cache.error)}</div>`
        : `
          <div class="section-block">
            <div class="entity-tags" style="margin-bottom:10px">
              <span class="badge ${isDist ? "ok" : "muted"}">${isDist ? "已下发" : "未下发"}</span>
              <span class="badge mono">${esc(srcText)}</span>
              ${meta ? `<span class="badge mono">SHA-256: ${esc((meta.sha256 ?? "").slice(0, 12))}</span>` : ""}
              ${meta ? `<span class="badge">${meta.fileCount} 个文件 · ${formatBytes(meta.size)}</span>` : ""}
            </div>
            ${meta?.description ? `<p style="margin:0 0 12px;color:var(--text-2);font-size:13px">${esc(meta.description)}</p>` : ""}
            <details class="fold">
              <summary><span>包含文件列表 (${(cache.files ?? []).length})</span></summary>
              <div class="fold-body">
                <div class="entity-tags">
                  ${(cache.files ?? []).map((f) => `<span class="badge mono">${esc(f)}</span>`).join("")}
                </div>
              </div>
            </details>
          </div>
          <div class="section-block">
            <div class="section-head">
              <h3>SKILL.md</h3>
              <button class="btn xs" data-copy-text="${esc(cache.content)}" data-copy-msg="已复制 SKILL.md 内容">${icon("copy")} 复制全文</button>
            </div>
            <pre class="code-view" style="max-height:calc(100vh - 340px)">${esc(cache.content)}</pre>
          </div>`;

    return `
      <div class="drawer-head">
        <div class="drawer-title-wrap">
          <h2 class="drawer-title" style="font-family:var(--mono)">${esc(name)}</h2>
          <p class="drawer-sub">服务端技能库只读内容预览</p>
        </div>
        <button class="icon-btn" data-close-drawer aria-label="关闭">${icon("x")}</button>
      </div>
      <div class="drawer-body">${body}</div>
      <div class="drawer-foot">
        <label class="switch ok">
          <input type="checkbox" data-skill-distribute="${esc(name)}"${isDist ? " checked" : ""} />
          <span>${isDist ? "已加入下发清单" : "加入下发清单"}</span>
        </label>
        <button class="btn small primary" data-close-drawer>关闭</button>
      </div>`;
  }

  /* ==========================================================================
     MODALS (Skill Import Wizard / New User / JSON Preview / Revoked Codes)
     ========================================================================== */

  function renderModal() {
    const overlay = $("#modal-overlay");
    const box = $("#modal");
    if (!state.modal) {
      if (state.totpSetup || state.totpStep !== "idle") resetTotpModalState();
      overlay.hidden = true;
      box.innerHTML = "";
      box.className = "modal";
      return;
    }

    const prevListScroll = box.querySelector(".tool-list")?.scrollTop ?? 0;

    let html = "";
    let sizeClass = "modal";
    const m = state.modal;
    if (m.type === "skill-import") {
      sizeClass = "modal modal-lg";
      html = buildSkillImportModal();
    } else if (m.type === "new-user") {
      sizeClass = "modal";
      html = buildNewUserModal();
    } else if (m.type === "json-preview") {
      sizeClass = "modal modal-lg";
      html = buildJsonPreviewModal();
    } else if (m.type === "revoked-codes") {
      sizeClass = "modal modal-sm";
      html = buildRevokedModal();
    } else if (m.type === "auth-security") {
      sizeClass = "modal";
      html = buildAuthSecurityModal();
    }

    box.className = sizeClass;
    box.innerHTML = html;
    overlay.hidden = false;

    const newList = box.querySelector(".tool-list");
    if (newList) newList.scrollTop = prevListScroll;
  }

  function buildSkillImportModal() {
    const scan = state.skillScan;
    let bodyHtml = "";

    if (!scan) {
      bodyHtml = `
        <div class="section-block">
          <label class="field">
            <span class="field-label">GitHub 仓库或子目录地址</span>
            <div style="display:flex;gap:8px">
              <input type="text" id="skill-url-input" value="${esc(state.skillUrlInput)}" placeholder="https://github.com/anthropics/skills 或 owner/repo" />
              <button class="btn primary" data-skill-inspect${state.skillScanning ? " disabled" : ""}>
                ${state.skillScanning ? `${icon("refresh", "spin")} 识别中…` : `${icon("search")} 识别技能`}
              </button>
            </div>
            <span class="field-hint">支持单技能或多技能仓库，快捷填入：<button type="button" class="btn xs ghost" style="height:auto;padding:1px 5px;color:var(--brand)" data-fill-skill-url="https://github.com/anthropics/skills">anthropics/skills</button></span>
          </label>
        </div>
        <div class="section-block">
          <div class="section-head"><h3>或者上传本地技能包</h3></div>
          <div class="dropzone" id="skill-dropzone">
            ${icon("upload")}
            <b>点击选择或拖拽 .zip / SKILL.md 文件到此处</b>
            <span>服务端会自动解压、校验规范并展示可供勾选的技能清单</span>
            <input type="file" id="skill-file-input" accept=".zip,.md,application/zip,text/markdown" hidden />
          </div>
        </div>`;
    } else {
      const q = state.skillScanSearch.trim().toLowerCase();
      const validCount = scan.skills.filter((s) => s.valid).length;
      const selectedCount = scan.skills.filter((s) => s.valid && state.skillSelectedIds.has(s.id)).length;
      const visible = scan.skills.filter((s) => {
        if (!q) return true;
        return s.name.toLowerCase().includes(q) || String(s.description ?? "").toLowerCase().includes(q);
      });
      const rows = visible
        .map((item) => {
          const checked = item.valid && state.skillSelectedIds.has(item.id);
          return `<label class="tool-item${item.valid ? (checked ? " checked" : "") : " invalid"}">
            <input type="checkbox" data-scan-toggle="${esc(item.id)}"${checked ? " checked" : ""}${item.valid ? "" : " disabled"} />
            <div class="tool-item-body">
              <div class="tool-item-head">
                <span class="tool-item-name">${esc(item.name)}</span>
                <span class="badge">${item.fileCount} 文件 · ${formatBytes(item.size)}</span>
                ${item.exists ? '<span class="badge warn">已安装·将覆盖</span>' : ""}
                ${!item.valid ? `<span class="badge brand">校验失败：${esc(item.error)}</span>` : ""}
              </div>
              ${item.description ? `<div class="tool-item-desc">${esc(item.description)}</div>` : ""}
            </div>
          </label>`;
        })
        .join("");

      bodyHtml = `
        <div class="toolbar" style="margin-bottom:10px">
          <div class="toolbar-left">
            <div class="search-box" style="width:220px">
              <span class="search-ic">${icon("search")}</span>
              <input type="search" id="skill-scan-search" value="${esc(state.skillScanSearch)}" placeholder="过滤扫描结果…" />
            </div>
            <span class="badge">共 ${scan.skills.length} 个 · 有效 ${validCount} 个</span>
          </div>
          <div class="toolbar-right">
            <button class="btn xs ghost" data-scan-select="all">全选有效</button>
            <button class="btn xs ghost" data-scan-select="none">全不选</button>
            <button class="btn xs ghost" data-scan-reset>重新选择来源</button>
          </div>
        </div>
        <div class="tool-list">${rows || '<div class="callout">没有匹配条目</div>'}</div>
        <div style="margin-top:12px">
          <label class="switch ok">
            <input type="checkbox" id="skill-install-distribute"${state.skillInstallAndDistribute ? " checked" : ""} />
            <span>安装后自动勾选为「下发给客户端」（还需点击右上角「发布变更」推送）</span>
          </label>
        </div>`;
    }

    const selectedCount = scan
      ? scan.skills.filter((s) => s.valid && state.skillSelectedIds.has(s.id)).length
      : 0;

    return `
      <div class="modal-head">
        <h2>导入技能到服务端技能库</h2>
        <button class="icon-btn" data-close-modal aria-label="关闭">${icon("x")}</button>
      </div>
      <div class="modal-body">${bodyHtml}</div>
      <div class="modal-foot">
        <button class="btn small" data-close-modal>取消</button>
        ${
          scan
            ? `<button class="btn small accent" data-scan-install${state.skillInstalling || selectedCount === 0 ? " disabled" : ""}>
                 ${state.skillInstalling ? `${icon("refresh", "spin")} 安装中…` : `${icon("download")} 安装选中技能 (${selectedCount})`}
               </button>`
            : ""
        }
      </div>`;
  }

  function buildNewUserModal() {
    if (state.createdUser) {
      const u = state.createdUser;
      const link = `${location.origin}/rikkahub.json?user=${u.code}`;
      const guide = `RikkaHub 远程配置接入信息\n姓名：${u.name || "未命名"}\n专属地址：${link}\n（在 App 设置 → 远程配置 中粘贴地址并同步即可）`;
      const userIdx = state.users.findIndex((x) => x.code === u.code);
      return `
        <div class="modal-head">
          <h2>用户已创建</h2>
          <button class="icon-btn" data-close-modal aria-label="关闭">${icon("x")}</button>
        </div>
        <div class="modal-body">
          <div class="callout ok" style="margin-bottom:14px">
            ${icon("check")}
            <div>已签发 6 位专属识别码，有效期至 <strong>${esc((u.expiresAt ?? "").slice(0, 10))}</strong>。</div>
          </div>
          <div style="text-align:center;padding:14px 0">
            <div style="font-size:12px;color:var(--muted);margin-bottom:6px">${esc(u.name || "新用户")} 的识别码</div>
            <span class="code-pill" style="font-size:24px;padding:7px 18px">${esc(u.code)}</span>
          </div>
          <label class="field" style="margin-top:8px">
            <span class="field-label">专属配置拉取地址</span>
            <div style="display:flex;gap:6px">
              <input type="text" value="${esc(link)}" readonly />
              <button class="btn small" data-copy-text="${esc(link)}">${icon("copy")} 复制</button>
            </div>
          </label>
        </div>
        <div class="modal-foot">
          <button class="btn small" data-copy-text="${esc(guide)}" data-copy-msg="已复制接入指引">${icon("copy")} 复制接入指引</button>
          ${userIdx >= 0 ? `<button class="btn small primary" data-created-open-user="${userIdx}">去配专属 MCP 密钥</button>` : ""}
          <button class="btn small ghost" data-close-modal>完成</button>
        </div>`;
    }

    return `
      <div class="modal-head">
        <h2>新增用户与识别码</h2>
        <button class="icon-btn" data-close-modal aria-label="关闭">${icon("x")}</button>
      </div>
      <div class="modal-body">
        <label class="field">
          <span class="field-label">用户姓名 / 备注（可选）</span>
          <input type="text" id="new-user-name-input" value="${esc(state.newUserName)}" placeholder="例如：张三、产品组-李四" autofocus />
          <span class="field-hint">服务端将自动分配唯一 6 位数字识别码，并隔离其远程工作区子目录。</span>
        </label>
      </div>
      <div class="modal-foot">
        <button class="btn small" data-close-modal>取消</button>
        <button class="btn small accent" data-create-user-submit${state.newUserCreating ? " disabled" : ""}>
          ${state.newUserCreating ? "生成中…" : "生成识别码"}
        </button>
      </div>`;
  }

  function buildJsonPreviewModal() {
    const shown = state.jsonPreviewMasked ? maskConfigForPreview(state.config) : state.config;
    const text = JSON.stringify(shown, null, 2);
    return `
      <div class="modal-head">
        <h2>当前配置 JSON 预览</h2>
        <button class="icon-btn" data-close-modal aria-label="关闭">${icon("x")}</button>
      </div>
      <div class="modal-body">
        <div class="toolbar" style="margin-bottom:10px">
          <div class="toolbar-left">
            <span class="badge ${state.jsonPreviewMasked ? "ok" : "brand"}">${state.jsonPreviewMasked ? "已自动脱敏密钥" : "明文模式"}</span>
            <span class="badge mono">v${state.config.version}</span>
          </div>
          <div class="toolbar-right">
            <button class="btn xs" data-toggle-json-mask>${icon(state.jsonPreviewMasked ? "eye" : "eyeOff")} ${state.jsonPreviewMasked ? "显示明文" : "切换脱敏"}</button>
            <button class="btn xs" data-copy-text="${esc(text)}" data-copy-msg="已复制配置 JSON">${icon("copy")} 复制</button>
          </div>
        </div>
        <pre class="code-view">${esc(text)}</pre>
      </div>
      <div class="modal-foot">
        <button class="btn small primary" data-close-modal>关闭</button>
      </div>`;
  }

  function buildRevokedModal() {
    return `
      <div class="modal-head">
        <h2>已作废的识别码 (${state.revokedCodes.length})</h2>
        <button class="icon-btn" data-close-modal aria-label="关闭">${icon("x")}</button>
      </div>
      <div class="modal-body">
        <p style="margin:0 0 12px;font-size:12.5px;color:var(--muted)">删除用户后识别码将永久进入作废列表，永远不会被再次签发给其他同事。</p>
        <div class="entity-tags">
          ${state.revokedCodes.map((c) => `<span class="badge mono">${esc(c)}</span>`).join("") || '<span class="field-hint">无记录</span>'}
        </div>
      </div>
      <div class="modal-foot">
        <button class="btn small primary" data-close-modal>知道了</button>
      </div>`;
  }

  function buildAuthSecurityModal() {
    const auth = state.auth ?? { totpEnabled: false, sessionTtlDays: 30 };
    const ttlDays = auth.sessionTtlDays ?? 30;
    const errHtml = state.totpError
      ? `<div class="login-error" style="margin-top:10px">${esc(state.totpError)}</div>`
      : "";

    let bodyHtml = "";
    let footHtml = `<button class="btn small" data-close-modal>关闭</button>`;

    if (state.totpStep === "verify-current") {
      bodyHtml = `
        <div class="callout info" style="margin-bottom:14px">
          ${icon("shield")}
          <div>更换验证器前，请先输入<strong>当前验证器</strong>显示的 6 位动态验证码以确认身份。</div>
        </div>
        <label class="field">
          <span class="field-label">当前 6 位动态验证码</span>
          <input
            type="text"
            id="totp-current-input"
            class="totp-code-input"
            inputmode="numeric"
            autocomplete="one-time-code"
            maxlength="7"
            placeholder="000 000"
            value="${esc(state.totpCurrentInput)}"
            autofocus
          />
        </label>
        ${errHtml}`;
      footHtml = `
        <button class="btn small" data-auth-cancel-step${state.totpBusy ? " disabled" : ""}>返回</button>
        <button class="btn small accent" data-auth-verify-current${state.totpBusy ? " disabled" : ""}>
          ${state.totpBusy ? "核验中…" : "下一步：生成新二维码"}
        </button>`;
    } else if (state.totpStep === "scan") {
      if (!state.totpSetup) {
        bodyHtml = `<div class="login-loading">正在本地生成二维码…</div>${errHtml}`;
      } else {
        const s = state.totpSetup;
        bodyHtml = `
          <div class="callout ${s.rotating ? "warn" : "info"}" style="margin-bottom:12px">
            ${icon("shield")}
            <div>
              ${
                s.rotating
                  ? "使用<strong>新设备验证器</strong>扫描下方二维码，并输入新生成的 6 位验证码完成换绑；换绑成功后旧设备与旧会话将立即失效。"
                  : "使用手机验证器（Apple 密码 / 1Password / Google Authenticator 等）扫描下方二维码，然后输入 6 位动态码激活；激活后<strong>旧密码登录将彻底停用</strong>。"
              }
            </div>
          </div>
          <div class="qr-stage">
            <div class="qr-card">${s.qrSvg}</div>
            <div class="qr-secret-row">
              <span class="field-hint" style="margin:0;flex:none">手动密钥</span>
              <code class="qr-secret-code">${esc(s.secretFormatted)}</code>
              <button class="btn xs" data-copy-text="${esc(s.secret)}" data-copy-msg="已复制 TOTP 密钥">${icon("copy")} 复制</button>
            </div>
          </div>
          <label class="field">
            <span class="field-label">输入验证器显示的 6 位验证码确认绑定</span>
            <input
              type="text"
              id="totp-confirm-input"
              class="totp-code-input"
              inputmode="numeric"
              autocomplete="one-time-code"
              maxlength="7"
              placeholder="000 000"
              value="${esc(state.totpCodeInput)}"
              autofocus
            />
            <span class="field-hint">二维码完全在本机生成，不经过任何外部服务；确认后本次登录自动续期 ${ttlDays} 天。</span>
          </label>
          ${errHtml}`;
        footHtml = `
          <button class="btn small" data-auth-cancel-step${state.totpBusy ? " disabled" : ""}>取消</button>
          <button class="btn small accent" data-auth-confirm-totp${state.totpBusy ? " disabled" : ""}>
            ${state.totpBusy ? "验证中…" : s.rotating ? "验证并完成换绑" : "验证并启用 TOTP"}
          </button>`;
      }
    } else if (auth.totpEnabled) {
      const enabledDate = auth.totpEnabledAt ? auth.totpEnabledAt.slice(0, 19).replace("T", " ") + " UTC" : "环境变量托管";
      bodyHtml = `
        <div class="callout ok">
          ${icon("check")}
          <div>
            <strong>动态口令（TOTP）已启用</strong>，静态管理密码登录已停用。当前免登录有效期为 <strong>${ttlDays} 天</strong>（启用时间：${esc(enabledDate)}）。
          </div>
        </div>
        ${
          auth.totpManagedByEnv
            ? `<div class="callout info" style="margin-top:10px">${icon("lock")}<div>当前密钥由环境变量 <code>ADMIN_TOTP_SECRET</code> 托管，如需轮换请修改环境变量并重启服务。</div></div>`
            : ""
        }
        <div class="auth-action-grid">
          ${
            auth.totpManagedByEnv
              ? ""
              : `<button class="btn small primary" data-auth-start-rotate>${icon("refresh")} 更换验证器</button>`
          }
          <button class="btn small" data-auth-revoke-all${state.totpBusy ? " disabled" : ""}>${icon("shield")} 下线其他设备</button>
          <button class="btn small danger" data-auth-logout${state.totpBusy ? " disabled" : ""}>${icon("logOut")} 退出当前登录</button>
        </div>
        <div class="auth-rescue-note">
          手机丢失或换机无法获取验证码时，SSH 登录服务器执行：<br/>
          <code>ADMIN_AUTH_FILE=${esc(auth.authFilePath || "/opt/rikkahub-config/data/admin-auth.json")} node server.mjs --reset-totp</code>（或删除该认证文件）并重启服务，即可回退到初始密码重新扫码绑定。
        </div>
        ${errHtml}`;
    } else {
      bodyHtml = `
        <div class="callout warn">
          ${icon("alert")}
          <div>尚未启用动态口令（TOTP），当前仍使用初始管理密码登录。</div>
        </div>
        <div class="auth-action-grid">
          <button class="btn small accent" data-auth-begin-bind${state.totpBusy ? " disabled" : ""}>${icon("shield")} 生成绑定二维码</button>
          <button class="btn small danger" data-auth-logout${state.totpBusy ? " disabled" : ""}>${icon("logOut")} 退出当前登录</button>
        </div>
        ${errHtml}`;
    }

    return `
      <div class="modal-head">
        <h2>管理后台安全认证</h2>
        <button class="icon-btn" data-close-modal aria-label="关闭">${icon("x")}</button>
      </div>
      <div class="modal-body">${bodyHtml}</div>
      <div class="modal-foot">${footHtml}</div>`;
  }

  /* ==========================================================================
     MAIN RENDER ORCHESTRATOR
     ========================================================================== */

  function renderMain() {
    // Preserve focus & cursor for search inputs
    const active = document.activeElement;
    const focusId = active && active.id ? active.id : null;
    const selStart = active && typeof active.selectionStart === "number" ? active.selectionStart : null;
    const selEnd = active && typeof active.selectionEnd === "number" ? active.selectionEnd : null;

    $("#sidebar-version").textContent = `v${state.config.version ?? 0}`;
    $("#n-providers").textContent = (state.config.providers ?? []).length;
    $("#n-mcp").textContent = (state.config.mcpServers ?? []).length;
    $("#n-skills").textContent = activeDistributedSkillCount();
    $("#n-workspaces").textContent = (state.config.workspaces ?? []).length;
    $("#n-assistants").textContent = (state.config.assistants ?? []).length;
    $("#n-users").textContent = state.users.length;

    const authDot = $("#auth-status-dot");
    const authLabel = $("#auth-status-label");
    if (authDot && authLabel) {
      const enabled = Boolean(state.auth?.totpEnabled);
      authDot.className = `status-dot ${enabled ? "ok" : "warn"}`;
      authLabel.textContent = enabled ? "动态口令已启用" : "绑定 TOTP 口令";
    }

    document.querySelectorAll("#nav .nav-item").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.view === state.view);
    });

    const meta = VIEWS[state.view] ?? VIEWS.overview;
    $("#view-title").textContent = meta.title;
    $("#view-desc").textContent = meta.desc;

    const primaryBtn = $("#btn-primary-action");
    if (meta.action) {
      primaryBtn.hidden = false;
      primaryBtn.dataset.action = meta.action.id;
      primaryBtn.innerHTML = `<span class="btn-icon">${icon(meta.action.icon)}</span><span>${esc(meta.action.label)}</span>`;
    } else {
      primaryBtn.hidden = true;
      primaryBtn.dataset.action = "";
    }

    let html = "";
    if (state.view === "overview") html = renderOverview();
    else if (state.view === "providers") html = renderProviders();
    else if (state.view === "defaults") html = renderDefaults();
    else if (state.view === "mcp") html = renderMcp();
    else if (state.view === "skills") html = renderSkills();
    else if (state.view === "workspaces") html = renderWorkspaces();
    else if (state.view === "assistants") html = renderAssistants();
    else if (state.view === "users") html = renderUsers();

    $("#content").innerHTML = html;
    renderDrawer();
    renderModal();
    updateDirtyChrome();

    // Restore focus if typing in a search input
    if (focusId) {
      const target = document.getElementById(focusId);
      if (target && (target.tagName === "INPUT" || target.tagName === "TEXTAREA")) {
        target.focus({ preventScroll: true });
        if (selStart !== null && selEnd !== null && typeof target.setSelectionRange === "function") {
          try {
            target.setSelectionRange(selStart, selEnd);
          } catch {
            // ignore non-selectable input types
          }
        }
      }
    }
  }

  /* ==========================================================================
     API OPERATIONS
     ========================================================================== */

  async function apiJson(url, options = {}) {
    const headers = { "X-RikkaHub-Admin": "1", ...(options.headers ?? {}) };
    const res = await fetch(url, { ...options, headers });
    if (res.status === 401) {
      toast("登录状态已失效，正在返回登录页…", "err");
      setTimeout(() => location.replace("/"), 500);
      throw new Error("unauthorized");
    }
    const data = await res.json().catch(() => ({}));
    return { ok: res.ok, status: res.status, data };
  }

  async function loadAll({ preserveDirty = false } = {}) {
    const dirtyInfo = getDirtyInfo();
    if (!preserveDirty && dirtyInfo.dirty) {
      const ok = await confirmDialog({
        title: "放弃未发布的修改？",
        message: "从服务器重新加载会丢弃当前尚未保存的更改，确定继续吗？",
        confirmText: "重新加载",
        danger: true,
      });
      if (!ok) return;
    }

    const [cfgRes, usrRes, sklRes, stRes, logRes, authRes] = await Promise.all([
      apiJson("/api/config"),
      apiJson("/api/users"),
      apiJson("/api/skills"),
      apiJson("/api/status"),
      apiJson("/api/logs"),
      apiJson("/api/auth/status"),
    ]);

    state.config = cfgRes.data;
    if (!state.config.defaults) state.config.defaults = {};
    state.config.toolHarness = {
      onDemandTools: true,
      onDemandThreshold: 8,
      codeMode: true,
      contextIndex: true,
      contextIndexThreshold: 16384,
      mcpToolIdleTimeoutSeconds: 120,
      mcpToolMaxTimeoutSeconds: 1800,
      ...(state.config.toolHarness ?? {}),
    };
    if (!Array.isArray(state.config.workspaces)) state.config.workspaces = [];
    if (!Array.isArray(state.config.skills)) state.config.skills = [];

    state.users = usrRes.data.users ?? [];
    state.revokedCodes = usrRes.data.revokedCodes ?? [];
    state.installedSkills = sklRes.data.skills ?? [];
    state.status = stRes.data ?? null;
    state.logs = Array.isArray(logRes.data) ? logRes.data : [];
    state.auth = authRes.data ?? null;

    snapshotBaselines();
    renderMain();
  }

  function resetTotpModalState() {
    state.totpStep = "idle";
    state.totpSetup = null;
    state.totpCodeInput = "";
    state.totpCurrentInput = "";
    state.totpBusy = false;
    state.totpError = "";
  }

  async function startTotpSetup(currentCode) {
    state.totpBusy = true;
    state.totpError = "";
    renderModal();
    try {
      const payload = currentCode ? { currentCode } : {};
      const res = await apiJson("/api/auth/totp/setup", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
      if (!res.ok) {
        state.totpError = res.data.error ?? "生成二维码失败";
        return;
      }
      state.totpSetup = res.data;
      state.totpStep = "scan";
      state.totpCodeInput = "";
      state.totpCurrentInput = "";
    } catch (error) {
      if (error.message !== "unauthorized") {
        state.totpError = `请求失败：${error.message}`;
      }
    } finally {
      state.totpBusy = false;
      renderModal();
      document.getElementById("totp-confirm-input")?.focus();
    }
  }

  async function openAuthSecurityModal() {
    resetTotpModalState();
    state.modal = { type: "auth-security" };
    if (state.auth && !state.auth.totpEnabled && !state.auth.totpManagedByEnv) {
      // 尚未绑定时一键直达二维码，省掉中间确认步
      state.totpStep = "scan";
      renderModal();
      await startTotpSetup();
    } else {
      renderModal();
    }
  }

  async function confirmTotpSetup() {
    const code = state.totpCodeInput.replace(/\D+/g, "");
    if (code.length !== 6) {
      state.totpError = "请输入验证器显示的 6 位数字验证码";
      renderModal();
      document.getElementById("totp-confirm-input")?.focus();
      return;
    }
    state.totpBusy = true;
    state.totpError = "";
    renderModal();
    try {
      const res = await apiJson("/api/auth/totp/confirm", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ code }),
      });
      if (!res.ok) {
        state.totpError = res.data.error ?? "验证失败，请重试";
        state.totpCodeInput = "";
        return;
      }
      const authRes = await apiJson("/api/auth/status");
      state.auth = authRes.data ?? state.auth;
      resetTotpModalState();
      state.modal = null;
      renderMain();
      toast("TOTP 动态口令已启用，旧密码登录已停用", "ok");
    } catch (error) {
      if (error.message !== "unauthorized") {
        state.totpError = `确认失败：${error.message}`;
      }
    } finally {
      state.totpBusy = false;
      if (state.modal?.type === "auth-security") {
        renderModal();
        document.getElementById("totp-confirm-input")?.focus();
      }
    }
  }

  async function revokeAllSessions() {
    const ok = await confirmDialog({
      title: "下线所有其他设备？",
      message: "将立即作废其他浏览器上的已登录会话，当前页面保持登录状态。",
      confirmText: "全部下线",
      danger: true,
    });
    if (!ok) return;
    state.totpBusy = true;
    renderModal();
    try {
      const res = await apiJson("/api/auth/revoke-all", { method: "POST" });
      if (!res.ok) {
        toast(res.data.error ?? "操作失败", "err");
        return;
      }
      toast("已下线所有其他已登录设备", "ok");
    } finally {
      state.totpBusy = false;
      renderModal();
    }
  }

  async function logoutAdmin() {
    const dirtyInfo = getDirtyInfo();
    if (dirtyInfo.dirty) {
      const ok = await confirmDialog({
        title: "有未发布的更改，确定退出登录？",
        message: "退出登录会离开当前页面，未发布的修改将丢失。",
        confirmText: "仍然退出",
        danger: true,
      });
      if (!ok) return;
    }
    try {
      await fetch("/api/auth/logout", {
        method: "POST",
        headers: { "X-RikkaHub-Admin": "1" },
      });
    } finally {
      location.replace("/");
    }
  }

  async function pollTelemetry() {
    if (state.view !== "overview") return;
    try {
      const [logRes, stRes] = await Promise.all([apiJson("/api/logs"), apiJson("/api/status")]);
      state.logs = Array.isArray(logRes.data) ? logRes.data : [];
      state.status = stRes.data ?? state.status;
      if (state.view === "overview" && !state.drawer && !state.modal) {
        renderMain();
      }
    } catch {
      // silent background polling error
    }
  }

  async function saveChanges() {
    const info = getDirtyInfo();
    if (!info.dirty) {
      toast("当前没有待发布的变更");
      return;
    }
    if (state.saving) return;
    state.saving = true;
    updateDirtyChrome();

    try {
      let newVersion = state.config.version;
      if (info.configDirty) {
        const res = await apiJson("/api/config", {
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(state.config),
        });
        if (!res.ok) {
          const detail = res.data.errors ? `\n${res.data.errors.join("\n")}` : "";
          toast(`${res.data.error ?? "配置保存失败"}${detail}`, "err");
          return;
        }
        newVersion = res.data.version;
        state.config.version = newVersion;
      }

      if (info.usersDirty) {
        const res = await apiJson("/api/users", {
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ users: state.users }),
        });
        if (!res.ok) {
          const detail = res.data.errors ? `\n${res.data.errors.join("\n")}` : "";
          toast(`${info.configDirty ? "基础配置已发布，但" : ""}用户保存失败：${res.data.error ?? ""}${detail}`, "err");
          if (info.configDirty) {
            state.baselineConfig = clone(state.config);
            renderMain();
          }
          return;
        }
      }

      // Refresh users/status/logs quietly so versions & timestamps stay exact
      const [usrRes, stRes, logRes] = await Promise.all([
        apiJson("/api/users"),
        apiJson("/api/status"),
        apiJson("/api/logs"),
      ]);
      state.users = usrRes.data.users ?? state.users;
      state.revokedCodes = usrRes.data.revokedCodes ?? state.revokedCodes;
      state.status = stRes.data ?? state.status;
      state.logs = Array.isArray(logRes.data) ? logRes.data : state.logs;
      state.userPreviewCache = {};

      snapshotBaselines();
      renderMain();

      const msg =
        info.configDirty && info.usersDirty
          ? `配置与用户已发布，当前版本 v${newVersion}`
          : info.configDirty
            ? `已发布到客户端，当前版本 v${newVersion}`
            : "用户专属配置已保存并生效";
      toast(msg, "ok");
    } catch (error) {
      if (error.message !== "unauthorized") toast(`发布失败：${error.message}`, "err");
    } finally {
      state.saving = false;
      updateDirtyChrome();
    }
  }

  async function testMcp(index) {
    const m = state.config.mcpServers?.[index];
    if (!m) return;
    state.mcpTestingKey = m.key;
    renderMain();
    try {
      const res = await apiJson("/api/mcp/test", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ key: m.key, type: m.type, url: m.url, headers: m.headers ?? [] }),
      });
      state.mcpTestResults[m.key] = res.data;
      if (res.data.ok) {
        toast(`${m.name || m.key} 连接正常（${res.data.ms}ms）`, "ok");
      } else {
        toast(`${m.name || m.key} 连接失败：${res.data.error ?? "未知错误"}`, "err");
      }
    } catch (error) {
      toast(`测试失败：${error.message}`, "err");
    } finally {
      state.mcpTestingKey = null;
      renderMain();
    }
  }

  async function fetchMcpTools(index) {
    const m = state.config.mcpServers?.[index];
    if (!m) return false;
    state.mcpFetchingKey = m.key;
    renderMain();
    try {
      const res = await apiJson("/api/mcp/tools", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ key: m.key, type: m.type, url: m.url, headers: m.headers ?? [] }),
      });
      if (!res.ok || !res.data.ok) {
        toast(`拉取工具失败：${res.data.error ?? "未知错误"}`, "err");
        return false;
      }
      state.mcpFetchedTools[m.key] = res.data.tools ?? [];
      toast(`已拉取 ${state.mcpFetchedTools[m.key].length} 个工具（${res.data.ms ?? 0}ms）`, "ok");
      return true;
    } catch (error) {
      toast(`拉取工具失败：${error.message}`, "err");
      return false;
    } finally {
      state.mcpFetchingKey = null;
      renderMain();
    }
  }

  async function inspectSkillSource(payload) {
    state.skillScanning = true;
    state.skillScan = null;
    renderModal();
    try {
      const res = await apiJson("/api/skills/inspect", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
      if (!res.ok) {
        toast(res.data.error ?? "识别失败", "err");
        return;
      }
      state.skillScan = res.data;
      state.skillScanSearch = "";
      state.skillSelectedIds = new Set(
        (res.data.skills ?? []).filter((s) => s.valid).map((s) => s.id),
      );
      toast(`识别到 ${res.data.skills.length} 个技能，请勾选后安装`, "ok");
    } catch (error) {
      toast(`识别失败：${error.message}`, "err");
    } finally {
      state.skillScanning = false;
      renderModal();
    }
  }

  async function handleSkillFileUpload(file) {
    if (!file) return;
    const buffer = await file.arrayBuffer();
    const bytes = new Uint8Array(buffer);
    let binary = "";
    const chunkSize = 0x8000;
    for (let i = 0; i < bytes.length; i += chunkSize) {
      binary += String.fromCharCode(...bytes.subarray(i, i + chunkSize));
    }
    await inspectSkillSource({ filename: file.name, contentBase64: btoa(binary) });
  }

  async function openSkillPreview(name) {
    state.drawer = { type: "skill", name };
    if (!state.skillPreviewCache[name]) {
      state.skillPreviewCache[name] = { loading: true };
      renderDrawer();
      try {
        const res = await apiJson(`/api/skills/${encodeURIComponent(name)}/preview`);
        if (!res.ok) {
          state.skillPreviewCache[name] = { error: res.data.error ?? "读取失败" };
        } else {
          state.skillPreviewCache[name] = { content: res.data.content ?? "", files: res.data.files ?? [] };
        }
      } catch (error) {
        state.skillPreviewCache[name] = { error: error.message };
      }
    }
    renderDrawer();
  }

  async function fetchUserPreview(code, masked = true) {
    state.userPreviewCache[code] = { loading: true, masked };
    renderDrawer();
    try {
      const res = await apiJson(`/api/users/${encodeURIComponent(code)}/preview?mask=${masked ? "1" : "0"}`);
      if (!res.ok) {
        state.userPreviewCache[code] = { error: res.data.error ?? "预览失败", masked };
      } else {
        state.userPreviewCache[code] = { masked: res.data.masked, config: res.data.config };
      }
    } catch (error) {
      state.userPreviewCache[code] = { error: error.message, masked };
    }
    renderDrawer();
  }

  async function updateSingleSkill(name, { silent = false } = {}) {
    state.skillUpdatingName = name;
    renderMain();
    try {
      const res = await apiJson(`/api/skills/${encodeURIComponent(name)}/update`, { method: "POST" });
      if (!res.ok) {
        if (!silent) toast(`更新 ${name} 失败：${res.data.error ?? "未知错误"}`, "err");
        return { ok: false, changed: false };
      }
      delete state.skillPreviewCache[name];
      if (!silent) {
        await refreshSkillsFromServer(res.data.configVersion);
        toast(
          res.data.changed
            ? `技能 ${name} 已更新${res.data.configVersion ? `（自动推送 v${res.data.configVersion}）` : ""}`
            : `技能 ${name} 已是最新`,
          "ok",
        );
      }
      return { ok: true, changed: Boolean(res.data.changed), configVersion: res.data.configVersion };
    } catch (error) {
      if (!silent) toast(`更新失败：${error.message}`, "err");
      return { ok: false, changed: false };
    } finally {
      state.skillUpdatingName = null;
      if (!silent) renderMain();
    }
  }

  async function refreshSkillsFromServer(bumpedVersion) {
    const sklRes = await apiJson("/api/skills");
    state.installedSkills = sklRes.data.skills ?? [];
    if (bumpedVersion != null) {
      state.config.version = bumpedVersion;
      if (state.baselineConfig) state.baselineConfig.version = bumpedVersion;
      // Sync updated hashes into config.skills without clobbering user's unsaved toggles
      const byName = new Map(state.installedSkills.map((s) => [s.name, s]));
      for (const list of [state.config.skills, state.baselineConfig?.skills]) {
        for (const item of list ?? []) {
          const meta = byName.get(item.name);
          if (meta) {
            item.sha256 = meta.sha256;
            item.size = meta.size;
          }
        }
      }
    }
  }

  /* ==========================================================================
     EVENT WIRING
     ========================================================================== */

  document.addEventListener("input", (e) => {
    const t = e.target;

    // Theme / searches
    if (t.id === "skill-search-input") {
      state.skillSearch = t.value;
      renderMain();
      return;
    }
    if (t.id === "user-search-input") {
      state.userSearch = t.value;
      renderMain();
      return;
    }
    if (t.id === "mcp-tool-search-input") {
      state.mcpToolSearch = t.value;
      renderDrawer();
      return;
    }
    if (t.id === "skill-url-input") {
      state.skillUrlInput = t.value;
      return;
    }
    if (t.id === "skill-scan-search") {
      state.skillScanSearch = t.value;
      renderModal();
      return;
    }
    if (t.id === "skill-install-distribute") {
      state.skillInstallAndDistribute = t.checked;
      return;
    }
    if (t.id === "new-user-name-input") {
      state.newUserName = t.value;
      return;
    }
    if (t.id === "totp-confirm-input") {
      const digits = t.value.replace(/\D+/g, "").slice(0, 6);
      const formatted = digits.length > 3 ? `${digits.slice(0, 3)} ${digits.slice(3)}` : digits;
      state.totpCodeInput = formatted;
      t.value = formatted;
      state.totpError = "";
      return;
    }
    if (t.id === "totp-current-input") {
      const digits = t.value.replace(/\D+/g, "").slice(0, 6);
      const formatted = digits.length > 3 ? `${digits.slice(0, 3)} ${digits.slice(3)}` : digits;
      state.totpCurrentInput = formatted;
      t.value = formatted;
      state.totpError = "";
      return;
    }

    // Skill scan checkboxes
    if (t.dataset.scanToggle) {
      if (t.checked) state.skillSelectedIds.add(t.dataset.scanToggle);
      else state.skillSelectedIds.delete(t.dataset.scanToggle);
      renderModal();
      return;
    }

    // Skill distribute toggle
    if (t.dataset.skillDistribute) {
      const name = t.dataset.skillDistribute;
      if (!Array.isArray(state.config.skills)) state.config.skills = [];
      const idx = state.config.skills.findIndex((s) => s.name === name);
      if (t.checked) {
        const meta = state.installedSkills.find((s) => s.name === name);
        const entry = {
          name,
          enabled: true,
          locked: true,
          sha256: meta?.sha256 ?? "",
          size: meta?.size ?? 0,
          downloadPath: `/skills/${encodeURIComponent(name)}.zip`,
        };
        if (idx >= 0) state.config.skills[idx] = { ...state.config.skills[idx], ...entry };
        else state.config.skills.push(entry);
      } else if (idx >= 0) {
        state.config.skills.splice(idx, 1);
      }
      renderMain();
      return;
    }

    // MCP tool allowlist mode toggle
    if (t.dataset.mcpToolMode !== undefined) {
      const idx = Number(t.dataset.mcpToolMode);
      const m = state.config.mcpServers?.[idx];
      if (!m) return;
      if (t.checked) {
        const fetched = state.mcpFetchedTools[m.key];
        if (Array.isArray(fetched) && fetched.length > 0) {
          m.enabledTools = fetched.map((x) => x.name);
          renderMain();
        } else {
          m.enabledTools = [];
          fetchMcpTools(idx).then((ok) => {
            if (ok && Array.isArray(m.enabledTools) && m.enabledTools.length === 0) {
              m.enabledTools = (state.mcpFetchedTools[m.key] ?? []).map((x) => x.name);
              renderMain();
            }
          });
        }
      } else {
        delete m.enabledTools;
        renderMain();
      }
      return;
    }

    // MCP individual tool toggle
    if (t.dataset.mcpToolToggle) {
      const sep = t.dataset.mcpToolToggle.indexOf("|");
      const idx = Number(t.dataset.mcpToolToggle.slice(0, sep));
      const toolName = t.dataset.mcpToolToggle.slice(sep + 1);
      const m = state.config.mcpServers?.[idx];
      if (!m) return;
      if (!Array.isArray(m.enabledTools)) m.enabledTools = [];
      const pos = m.enabledTools.indexOf(toolName);
      if (t.checked && pos < 0) m.enabledTools.push(toolName);
      if (!t.checked && pos >= 0) m.enabledTools.splice(pos, 1);
      renderMain();
      return;
    }

    // Assistant unified model select
    if (t.dataset.assistantModel !== undefined) {
      const idx = Number(t.dataset.assistantModel);
      const a = state.config.assistants?.[idx];
      if (!a) return;
      const raw = t.value;
      const slash = raw.indexOf("/");
      if (slash > 0) {
        a.providerKey = raw.slice(0, slash);
        a.modelKey = raw.slice(slash + 1);
      } else {
        a.providerKey = null;
        a.modelKey = null;
      }
      renderMain();
      return;
    }

    // Generic data-path binding
    if (!t.dataset.path) return;
    let val;
    if (t.type === "checkbox") val = t.checked;
    else if (t.type === "number") val = t.value === "" ? null : Number(t.value);
    else if (t.tagName === "SELECT") val = t.value === "" ? null : t.value;
    else val = t.value;

    // MCP 地址常是从聊天窗口粘来的，会带上空格：这些空白会被编码成 %20 发出去，
    // key 之类的参数直接失效（服务端表现为「连接正常但一个工具都没有」）
    if (t.dataset.path.startsWith("mcpServers.") && t.dataset.path.endsWith(".url")) {
      val = String(val ?? "").replace(/\s+/g, "");
    }

    if (t.dataset.ref) {
      const raw = t.value;
      const slash = raw.indexOf("/");
      setPath(t.dataset.path, slash > 0 ? { providerKey: raw.slice(0, slash), modelKey: raw.slice(slash + 1) } : null);
      renderMain();
      return;
    }

    if (t.dataset.value) {
      const list = ensureArrayAt(t.dataset.path);
      const key = t.dataset.value;
      const pos = list.indexOf(key);
      if (t.checked && pos < 0) list.push(key);
      if (!t.checked && pos >= 0) list.splice(pos, 1);
      renderMain();
      return;
    }

    setPath(t.dataset.path, val);
    // Re-render dynamically for authType switch, select changes, or checkboxes; avoid rebuilding drawer on every keystroke
    const needsStructuralRerender =
      t.tagName === "SELECT" ||
      t.type === "checkbox" ||
      t.dataset.path.endsWith(".remoteRoot") ||
      t.dataset.path.endsWith(".remoteDirNaming");
    if (needsStructuralRerender) {
      renderMain();
    } else {
      updateDirtyChrome();
      // Live update character count on systemPrompt textarea
      if (t.tagName === "TEXTAREA" && t.dataset.path.endsWith(".systemPrompt")) {
        const label = t.closest(".field")?.querySelector(".field-label span:last-child");
        if (label) label.textContent = `${t.value.length} 字`;
      }
    }
  });

  document.addEventListener("change", async (e) => {
    if (e.target.dataset?.fallbackIndex !== undefined) {
      const idx = Number(e.target.dataset.fallbackIndex);
      const list = state.config.defaults?.fallbackChatModels;
      if (Array.isArray(list) && idx >= 0 && idx < list.length) {
        const raw = e.target.value;
        const slash = raw.indexOf("/");
        list[idx] =
          slash > 0 ? { providerKey: raw.slice(0, slash), modelKey: raw.slice(slash + 1) } : { providerKey: "", modelKey: "" };
        renderMain();
      }
      return;
    }
    if (e.target.id === "skill-file-input") {
      const file = e.target.files?.[0];
      e.target.value = "";
      if (file) await handleSkillFileUpload(file);
    }
  });

  document.addEventListener("keydown", (e) => {
    // Cmd+S / Ctrl+S to publish
    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "s") {
      e.preventDefault();
      saveChanges();
      return;
    }
    if (e.key === "Escape") {
      if (!$("#confirm-overlay").hidden) {
        closeConfirm(false);
      } else if (state.modal) {
        state.modal = null;
        renderModal();
      } else if (state.drawer) {
        state.drawer = null;
        renderMain();
      }
      return;
    }
    if (e.target.id === "skill-url-input" && e.key === "Enter" && !state.skillScanning) {
      e.preventDefault();
      const u = state.skillUrlInput.trim();
      if (u) inspectSkillSource({ url: u });
    }
    if (e.target.id === "new-user-name-input" && e.key === "Enter" && !state.newUserCreating) {
      e.preventDefault();
      document.querySelector("[data-create-user-submit]")?.click();
    }
    if (e.target.id === "mcp-manual-tool-input" && e.key === "Enter") {
      e.preventDefault();
      document.querySelector("[data-mcp-manual-add]")?.click();
    }
    if (e.target.id === "totp-confirm-input" && e.key === "Enter" && !state.totpBusy) {
      e.preventDefault();
      confirmTotpSetup();
    }
    if (e.target.id === "totp-current-input" && e.key === "Enter" && !state.totpBusy) {
      e.preventDefault();
      document.querySelector("[data-auth-verify-current]")?.click();
    }
  });

  // Drag & drop inside Skill Import modal
  document.addEventListener("dragover", (e) => {
    const dz = e.target.closest("#skill-dropzone");
    if (!dz) return;
    e.preventDefault();
    dz.classList.add("dragover");
  });
  document.addEventListener("dragleave", (e) => {
    const dz = e.target.closest("#skill-dropzone");
    if (dz) dz.classList.remove("dragover");
  });
  document.addEventListener("drop", async (e) => {
    const dz = e.target.closest("#skill-dropzone");
    if (!dz) return;
    e.preventDefault();
    dz.classList.remove("dragover");
    const file = e.dataTransfer?.files?.[0];
    if (file) await handleSkillFileUpload(file);
  });

  document.addEventListener("click", async (e) => {
    // Dropzone click
    if (e.target.closest("#skill-dropzone") && e.target.id !== "skill-file-input") {
      $("#skill-file-input")?.click();
      return;
    }

    // Backdrop closes overlays
    if (e.target.id === "drawer-overlay") {
      state.drawer = null;
      renderMain();
      return;
    }
    if (e.target.id === "modal-overlay") {
      state.modal = null;
      renderModal();
      return;
    }
    if (e.target.id === "confirm-overlay") {
      closeConfirm(false);
      return;
    }
    if (e.target.id === "sidebar-backdrop") {
      $("#shell").classList.remove("sidebar-open");
      return;
    }

    const btn = e.target.closest("button");
    if (!btn) return;

    // Confirm modal actions
    if (btn.dataset.confirmOk !== undefined) return closeConfirm(true);
    if (btn.dataset.confirmCancel !== undefined) return closeConfirm(false);

    // Close drawer / modal
    if (btn.dataset.closeDrawer !== undefined) {
      state.drawer = null;
      renderMain();
      return;
    }
    if (btn.dataset.closeModal !== undefined) {
      state.modal = null;
      renderModal();
      return;
    }

    // Theme switcher
    if (btn.dataset.themeSet) {
      const pref = btn.dataset.themeSet;
      localStorage.setItem("rikkahub-theme", pref);
      applyTheme(pref);
      return;
    }

    // Mobile sidebar toggle
    if (btn.id === "btn-menu") {
      $("#shell").classList.toggle("sidebar-open");
      return;
    }

    // Navigation
    const navTarget = btn.dataset.view || btn.dataset.nav;
    if (navTarget) {
      state.view = navTarget;
      state.drawer = null;
      $("#shell").classList.remove("sidebar-open");
      renderMain();
      return;
    }

    // Copy helpers
    if (btn.dataset.copyText !== undefined) {
      await copyText(btn.dataset.copyText, btn.dataset.copyMsg || "已复制到剪贴板");
      return;
    }
    if (btn.dataset.copyInput) {
      const inp = document.getElementById(btn.dataset.copyInput);
      if (inp) await copyText(inp.value);
      return;
    }
    if (btn.dataset.toggleSecret) {
      const inp = document.getElementById(btn.dataset.toggleSecret);
      if (inp) {
        const show = inp.type === "password";
        inp.type = show ? "text" : "password";
        btn.innerHTML = icon(show ? "eyeOff" : "eye");
      }
      return;
    }

    // Open drawer
    if (btn.dataset.openDrawer) {
      const parts = btn.dataset.openDrawer.split(":");
      const type = parts[0];
      if (type === "skill") {
        await openSkillPreview(parts.slice(1).join(":"));
        return;
      }
      const index = Number(parts[1]);
      const tab = parts[2] || (type === "mcp" ? "general" : type === "user" ? "config" : undefined);
      state.mcpToolSearch = "";
      state.mcpToolFilter = "all";
      state.drawer = { type, index, tab };
      renderDrawer();
      if (type === "user" && tab === "preview") {
        const u = state.users[index];
        if (u) await fetchUserPreview(u.code, true);
      }
      return;
    }

    // Switch drawer tab
    if (btn.dataset.drawerTab && state.drawer) {
      state.drawer.tab = btn.dataset.drawerTab;
      renderDrawer();
      if (state.drawer.type === "user" && state.drawer.tab === "preview") {
        const u = state.users[state.drawer.index];
        if (u) await fetchUserPreview(u.code, true);
      }
      return;
    }

    // User preview mask toggle
    if (btn.dataset.userPreviewMask) {
      const code = btn.dataset.userPreviewMask;
      const cur = state.userPreviewCache[code];
      await fetchUserPreview(code, cur ? !cur.masked : false);
      return;
    }

    // Global JSON preview mask toggle
    if (btn.dataset.toggleJsonMask !== undefined) {
      state.jsonPreviewMasked = !state.jsonPreviewMasked;
      renderModal();
      return;
    }

    // Filters
    if (btn.dataset.logFilter) {
      state.logFilter = btn.dataset.logFilter;
      renderMain();
      return;
    }
    if (btn.dataset.skillFilter) {
      state.skillFilter = btn.dataset.skillFilter;
      renderMain();
      return;
    }
    if (btn.dataset.mcpToolFilter) {
      state.mcpToolFilter = btn.dataset.mcpToolFilter;
      renderDrawer();
      return;
    }

    // Primary / Toolbar Actions
    const action = btn.dataset.action;
    if (action === "add-fallback-chat-model") {
      state.config.defaults = state.config.defaults ?? {};
      const list = Array.isArray(state.config.defaults.fallbackChatModels)
        ? state.config.defaults.fallbackChatModels
        : [];
      list.push({ providerKey: "", modelKey: "" });
      state.config.defaults.fallbackChatModels = list;
      renderMain();
      return;
    }
    if (btn.dataset.removeFallback !== undefined) {
      const idx = Number(btn.dataset.removeFallback);
      const list = state.config.defaults?.fallbackChatModels;
      if (Array.isArray(list) && idx >= 0 && idx < list.length) {
        list.splice(idx, 1);
        if (list.length === 0) delete state.config.defaults.fallbackChatModels;
        renderMain();
      }
      return;
    }
    if (action === "add-provider") {
      state.config.providers.push({
        key: `provider-${Date.now() % 100000}`,
        locked: true,
        type: "openai",
        name: "新 AI 提供商",
        enabled: true,
        baseUrl: "",
        apiKey: "",
        customHeaders: [],
        models: [],
      });
      state.drawer = { type: "provider", index: state.config.providers.length - 1 };
      renderMain();
      return;
    }
    if (action === "add-mcp") {
      state.config.mcpServers.push({
        key: `mcp-${Date.now() % 100000}`,
        locked: true,
        type: "streamable_http",
        name: "新 MCP 服务",
        enabled: true,
        url: "",
        headers: [],
      });
      state.drawer = { type: "mcp", index: state.config.mcpServers.length - 1, tab: "general" };
      renderMain();
      return;
    }
    if (action === "add-workspace") {
      state.config.workspaces.push({
        key: `workspace-${Date.now() % 100000}`,
        locked: true,
        enabled: true,
        name: "远程工作区",
        type: "ssh",
        host: "",
        port: 22,
        username: "",
        authType: "private_key",
        password: "",
        privateKey: "",
        passphrase: "",
        hostKey: { type: "ssh-ed25519", key: "" },
        remoteRoot: "/srv/rikkahub",
        remoteDirNaming: "code",
        remoteSkillsDir: "/srv/rikkahub-skills/published",
      });
      state.drawer = { type: "workspace", index: state.config.workspaces.length - 1 };
      renderMain();
      return;
    }
    if (action === "add-assistant") {
      state.config.assistants.push({
        key: `assistant-${Date.now() % 100000}`,
        locked: true,
        name: "新助手",
        systemPrompt: "",
        enableWebSearch: true,
        messageTemplate: "{{ message }}",
        streamOutput: true,
        backgroundOpacity: 1,
        useGradientBackground: false,
        allowConversationSystemPrompt: false,
        mcpServerKeys: [],
      });
      state.drawer = { type: "assistant", index: state.config.assistants.length - 1 };
      renderMain();
      return;
    }
    if (action === "open-skill-import") {
      state.skillScan = null;
      state.skillSelectedIds = new Set();
      state.skillScanSearch = "";
      state.modal = { type: "skill-import" };
      renderModal();
      return;
    }
    if (action === "open-new-user") {
      state.newUserName = "";
      state.createdUser = null;
      state.modal = { type: "new-user" };
      renderModal();
      return;
    }
    if (action === "show-revoked") {
      state.modal = { type: "revoked-codes" };
      renderModal();
      return;
    }
    if (action === "bump-version") {
      const ok = await confirmDialog({
        title: "手动推送新版本？",
        message: "这会将配置版本号 +1，促使所有客户端在下次轮询时重新同步当前配置。",
        confirmText: "立即推送",
      });
      if (!ok) return;
      const res = await apiJson("/api/config/bump", { method: "POST" });
      if (!res.ok) {
        toast(res.data.error ?? "推送失败", "err");
        return;
      }
      state.config.version = res.data.version;
      if (state.baselineConfig) state.baselineConfig.version = res.data.version;
      toast(`已推送新版本 v${res.data.version}`, "ok");
      renderMain();
      return;
    }
    if (action === "renew-all") {
      const res = await apiJson("/api/users/renew-all", { method: "POST" });
      if (!res.ok) {
        toast(res.data.error ?? "批量续期失败", "err");
        return;
      }
      await loadAll({ preserveDirty: true });
      toast(`已为 ${res.data.renewed} 位用户续期`, "ok");
      return;
    }
    if (action === "update-all-skills") {
      const ghSkills = state.installedSkills.filter((s) => s.source?.type === "github");
      if (!ghSkills.length) return;
      state.skillUpdatingAll = true;
      renderMain();
      let changedCount = 0;
      let failCount = 0;
      let lastVersion = null;
      for (const s of ghSkills) {
        const r = await updateSingleSkill(s.name, { silent: true });
        if (!r.ok) failCount += 1;
        else if (r.changed) changedCount += 1;
        if (r.configVersion != null) lastVersion = r.configVersion;
      }
      state.skillUpdatingAll = false;
      await refreshSkillsFromServer(lastVersion);
      renderMain();
      toast(
        `检查完成：共 ${ghSkills.length} 个，更新 ${changedCount} 个${failCount ? `，失败 ${failCount} 个` : ""}`,
        failCount ? "err" : "ok",
      );
      return;
    }

    // Skill import modal actions
    if (btn.dataset.fillSkillUrl) {
      state.skillUrlInput = btn.dataset.fillSkillUrl;
      const inp = $("#skill-url-input");
      if (inp) inp.value = state.skillUrlInput;
      return;
    }
    if (btn.dataset.skillInspect !== undefined) {
      const url = state.skillUrlInput.trim();
      if (!url) return toast("请先输入 GitHub 链接", "err");
      await inspectSkillSource({ url });
      return;
    }
    if (btn.dataset.scanSelect) {
      if (state.skillScan) {
        state.skillSelectedIds =
          btn.dataset.scanSelect === "all"
            ? new Set(state.skillScan.skills.filter((s) => s.valid).map((s) => s.id))
            : new Set();
        renderModal();
      }
      return;
    }
    if (btn.dataset.scanReset !== undefined) {
      state.skillScan = null;
      state.skillSelectedIds = new Set();
      renderModal();
      return;
    }
    if (btn.dataset.scanInstall !== undefined) {
      if (!state.skillScan || state.skillSelectedIds.size === 0) return;
      state.skillInstalling = true;
      renderModal();
      try {
        const res = await apiJson("/api/skills/install", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            scanId: state.skillScan.scanId,
            skillIds: [...state.skillSelectedIds],
          }),
        });
        if (!res.ok) {
          toast(res.data.error ?? "安装失败", "err");
          return;
        }
        const installed = res.data.installed ?? [];
        await refreshSkillsFromServer(res.data.configVersion);
        if (state.skillInstallAndDistribute) {
          if (!Array.isArray(state.config.skills)) state.config.skills = [];
          for (const item of installed) {
            const existsIdx = state.config.skills.findIndex((s) => s.name === item.name);
            const entry = {
              name: item.name,
              enabled: true,
              locked: true,
              sha256: item.sha256,
              size: item.size,
              downloadPath: `/skills/${encodeURIComponent(item.name)}.zip`,
            };
            if (existsIdx >= 0) state.config.skills[existsIdx] = { ...state.config.skills[existsIdx], ...entry };
            else state.config.skills.push(entry);
          }
        }
        state.skillScan = null;
        state.skillSelectedIds = new Set();
        state.modal = null;
        renderMain();
        toast(
          `已安装 ${installed.length} 个技能${state.skillInstallAndDistribute ? "并加入下发清单，记得点击「发布变更」" : ""}`,
          "ok",
        );
      } catch (error) {
        toast(`安装失败：${error.message}`, "err");
      } finally {
        state.skillInstalling = false;
        renderModal();
      }
      return;
    }

    // Skill row actions
    if (btn.dataset.skillToggleLock) {
      const entry = distributedSkillEntry(btn.dataset.skillToggleLock);
      if (entry) {
        entry.locked = entry.locked === false;
        renderMain();
      }
      return;
    }
    if (btn.dataset.skillUpdate) {
      await updateSingleSkill(btn.dataset.skillUpdate);
      return;
    }
    if (btn.dataset.skillDelete) {
      const name = btn.dataset.skillDelete;
      const isDist = Boolean(distributedSkillEntry(name));
      const ok = await confirmDialog({
        title: `删除技能「${name}」？`,
        message: isDist
          ? "该技能当前处于下发状态，删除后客户端同步时会自动卸载并禁用，且工作区共享目录也会同步移除。"
          : "将从服务端技能库永久移除该技能文件。",
        confirmText: "确认删除",
        danger: true,
      });
      if (!ok) return;
      const res = await apiJson(`/api/skills/${encodeURIComponent(name)}`, { method: "DELETE" });
      if (!res.ok) {
        toast(res.data.error ?? "删除失败", "err");
        return;
      }
      delete state.skillPreviewCache[name];
      state.config.skills = (state.config.skills ?? []).filter((s) => s.name !== name);
      if (state.baselineConfig) {
        state.baselineConfig.skills = (state.baselineConfig.skills ?? []).filter((s) => s.name !== name);
      }
      if (state.drawer?.type === "skill" && state.drawer.name === name) state.drawer = null;
      await refreshSkillsFromServer(res.data.configVersion);
      renderMain();
      toast(`已删除技能 ${name}`, "ok");
      return;
    }

    // Create new user submit
    if (btn.dataset.createUserSubmit !== undefined) {
      state.newUserCreating = true;
      renderModal();
      try {
        const res = await apiJson("/api/users/generate", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ name: state.newUserName.trim() }),
        });
        if (!res.ok) {
          toast(res.data.error ?? "生成失败", "err");
          return;
        }
        const newUser = {
          code: res.data.code,
          name: res.data.name ?? state.newUserName.trim(),
          version: 0,
          overrides: {},
          expiresAt: res.data.codeExpiresAt,
          expired: false,
          lastUsedAt: null,
          lastIp: null,
        };
        state.users.push(newUser);
        if (state.baselineUsers) state.baselineUsers.push(clone(newUser));
        state.createdUser = { code: newUser.code, name: newUser.name, expiresAt: newUser.expiresAt };
        renderMain();
      } catch (error) {
        toast(`生成失败：${error.message}`, "err");
      } finally {
        state.newUserCreating = false;
        renderModal();
      }
      return;
    }
    if (btn.dataset.createdOpenUser !== undefined) {
      const idx = Number(btn.dataset.createdOpenUser);
      state.modal = null;
      state.drawer = { type: "user", index: idx, tab: "config" };
      renderMain();
      return;
    }

    // Safety auth / TOTP modal actions
    if (btn.dataset.openAuthModal !== undefined) {
      await openAuthSecurityModal();
      return;
    }
    if (btn.dataset.authBeginBind !== undefined) {
      state.totpStep = "scan";
      await startTotpSetup();
      return;
    }
    if (btn.dataset.authStartRotate !== undefined) {
      state.totpStep = "verify-current";
      state.totpCurrentInput = "";
      state.totpError = "";
      renderModal();
      document.getElementById("totp-current-input")?.focus();
      return;
    }
    if (btn.dataset.authVerifyCurrent !== undefined) {
      const code = state.totpCurrentInput.replace(/\D+/g, "");
      if (code.length !== 6) {
        state.totpError = "请输入当前验证器的 6 位数字验证码";
        renderModal();
        document.getElementById("totp-current-input")?.focus();
        return;
      }
      await startTotpSetup(code);
      return;
    }
    if (btn.dataset.authConfirmTotp !== undefined) {
      await confirmTotpSetup();
      return;
    }
    if (btn.dataset.authCancelStep !== undefined) {
      resetTotpModalState();
      renderModal();
      return;
    }
    if (btn.dataset.authRevokeAll !== undefined) {
      await revokeAllSessions();
      return;
    }
    if (btn.dataset.authLogout !== undefined) {
      await logoutAdmin();
      return;
    }

    // User renew / delete
    if (btn.dataset.renewUser) {
      const code = btn.dataset.renewUser;
      const res = await apiJson("/api/users/renew", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ code }),
      });
      if (!res.ok) return toast(res.data.error ?? "续期失败", "err");
      const target = state.users.find((u) => u.code === code);
      if (target) {
        target.expiresAt = res.data.codeExpiresAt;
        target.expired = false;
      }
      renderMain();
      toast(`用户 ${code} 已续期至 ${res.data.codeExpiresAt.slice(0, 10)}`, "ok");
      return;
    }
    if (btn.dataset.deleteUser) {
      const code = btn.dataset.deleteUser;
      const u = state.users.find((x) => x.code === code);
      const ok = await confirmDialog({
        title: `删除用户 ${code}${u?.name ? ` (${u.name})` : ""}？`,
        message: "删除后该 6 位识别码会立即永久作废，客户端将无法继续拉取配置，且该码不会再被分配给其他人。",
        confirmText: "删除并作废",
        danger: true,
      });
      if (!ok) return;
      const res = await apiJson(`/api/users/${encodeURIComponent(code)}`, { method: "DELETE" });
      if (!res.ok) return toast(res.data.error ?? "删除失败", "err");
      state.users = state.users.filter((x) => x.code !== code);
      if (state.baselineUsers) state.baselineUsers = state.baselineUsers.filter((x) => x.code !== code);
      if (!state.revokedCodes.includes(code)) state.revokedCodes.push(code);
      if (state.drawer?.type === "user") state.drawer = null;
      renderMain();
      toast(`已删除用户 ${code}，识别码已作废`, "ok");
      return;
    }

    // MCP test & tool fetch & select
    if (btn.dataset.testMcp !== undefined) {
      await testMcp(Number(btn.dataset.testMcp));
      return;
    }
    if (btn.dataset.fetchMcpTools !== undefined) {
      await fetchMcpTools(Number(btn.dataset.fetchMcpTools));
      return;
    }
    if (btn.dataset.mcpToolSelect) {
      const [idxStr, mode] = btn.dataset.mcpToolSelect.split("|");
      const idx = Number(idxStr);
      const m = state.config.mcpServers?.[idx];
      if (!m) return;
      const q = state.mcpToolSearch.trim().toLowerCase();
      const fetched = state.mcpFetchedTools[m.key] ?? [];
      const pool = [...new Set([...fetched.map((t) => t.name), ...(m.enabledTools ?? [])])];
      const matching = pool.filter((name) => {
        if (!q) return true;
        const desc = fetched.find((t) => t.name === name)?.description ?? "";
        return name.toLowerCase().includes(q) || desc.toLowerCase().includes(q);
      });
      const set = new Set(m.enabledTools ?? []);
      if (mode === "all") matching.forEach((n) => set.add(n));
      else matching.forEach((n) => set.delete(n));
      m.enabledTools = [...set];
      renderMain();
      return;
    }
    if (btn.dataset.mcpManualAdd !== undefined) {
      const idx = Number(btn.dataset.mcpManualAdd);
      const m = state.config.mcpServers?.[idx];
      const inp = $("#mcp-manual-tool-input");
      const name = String(inp?.value ?? "").trim();
      if (!m || !name) return;
      if (!Array.isArray(m.enabledTools)) m.enabledTools = [];
      if (!m.enabledTools.includes(name)) m.enabledTools.push(name);
      if (inp) inp.value = "";
      renderMain();
      return;
    }

    // Nested add / remove operations
    if (btn.dataset.addModel !== undefined) {
      const p = state.config.providers[Number(btn.dataset.addModel)];
      if (!Array.isArray(p.models)) p.models = [];
      p.models.push({
        key: `model-${Date.now() % 100000}`,
        modelId: "",
        displayName: "",
        enabled: true,
        abilities: ["tool"],
        builtInSearch: true,
      });
      renderMain();
      return;
    }
    if (btn.dataset.addHeader) {
      const arr = ensureArrayAt(btn.dataset.addHeader);
      arr.push({ name: "Authorization", value: "" });
      renderMain();
      return;
    }
    if (btn.dataset.addUserHeader) {
      const [idxStr, mcpKey] = btn.dataset.addUserHeader.split("|");
      const u = state.users[Number(idxStr)];
      if (!u) return;
      if (!u.overrides) u.overrides = {};
      if (!u.overrides.mcpServers) u.overrides.mcpServers = {};
      if (!u.overrides.mcpServers[mcpKey]) u.overrides.mcpServers[mcpKey] = {};
      if (!Array.isArray(u.overrides.mcpServers[mcpKey].headers)) u.overrides.mcpServers[mcpKey].headers = [];
      u.overrides.mcpServers[mcpKey].headers.push({ name: "Authorization", value: "" });
      renderMain();
      return;
    }
    if (btn.dataset.addJump !== undefined) {
      const w = state.config.workspaces[Number(btn.dataset.addJump)];
      if (w) {
        w.jumpHost = {
          host: "",
          port: 22,
          username: "",
          authType: "private_key",
          password: "",
          privateKey: "",
          passphrase: "",
          hostKey: { type: "ssh-ed25519", key: "" },
        };
        renderMain();
      }
      return;
    }
    if (btn.dataset.removeJump !== undefined) {
      const w = state.config.workspaces[Number(btn.dataset.removeJump)];
      if (w) {
        delete w.jumpHost;
        renderMain();
      }
      return;
    }
    if (btn.dataset.deleteItem) {
      const [section, idxStr] = btn.dataset.deleteItem.split(":");
      const idx = Number(idxStr);
      const item = state.config[section]?.[idx];
      if (!item) return;
      const ok = await confirmDialog({
        title: `删除「${item.name || item.key}」？`,
        message: "删除后需点击「发布变更」才会同步到客户端。",
        confirmText: "删除",
        danger: true,
      });
      if (!ok) return;
      state.config[section].splice(idx, 1);
      state.drawer = null;
      renderMain();
      return;
    }
    if (btn.dataset.remove) {
      const { root, parts } = resolvePath(btn.dataset.remove);
      const last = parts.pop();
      let node = root;
      for (const p of parts) node = node[/^\d+$/.test(p) ? Number(p) : p];
      if (Array.isArray(node)) node.splice(Number(last), 1);
      renderMain();
    }
  });

  // Static topbar / footer buttons
  $("#btn-save").addEventListener("click", saveChanges);
  $("#btn-dirty-save").addEventListener("click", saveChanges);
  $("#btn-discard").addEventListener("click", async () => {
    const ok = await confirmDialog({
      title: "放弃所有未发布的修改？",
      message: "页面将恢复到最近一次已保存的状态，未发布的改动无法找回。",
      confirmText: "放弃修改",
      danger: true,
    });
    if (!ok) return;
    state.config = clone(state.baselineConfig);
    state.users = clone(state.baselineUsers);
    state.drawer = null;
    renderMain();
    toast("已撤销所有未保存修改");
  });
  $("#btn-reload").addEventListener("click", async () => {
    await loadAll();
    toast("已同步服务器最新数据");
  });
  $("#btn-json-preview").addEventListener("click", () => {
    state.jsonPreviewMasked = true;
    state.modal = { type: "json-preview" };
    renderModal();
  });
  $("#btn-copy-endpoint").addEventListener("click", () => {
    copyText($("#endpoint").textContent, "下发地址已复制");
  });
  $("#btn-auth-settings").addEventListener("click", () => {
    openAuthSecurityModal();
  });
  $("#btn-logout").addEventListener("click", () => {
    logoutAdmin();
  });

  window.addEventListener("beforeunload", (e) => {
    if (getDirtyInfo().dirty) {
      e.preventDefault();
      e.returnValue = "";
    }
  });

  /* ---------- Bootstrap ---------- */
  (async () => {
    initTheme();
    hydrateStaticIcons();
    $("#endpoint").textContent = `${location.origin}/rikkahub.json`;
    try {
      await loadAll({ preserveDirty: true });
    } catch {
      // auth prompt / toast already shown
    }
    setInterval(pollTelemetry, 6000);
  })();
})();
