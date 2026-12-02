#!/usr/bin/env node
// 远程配置下发后台
//
// 客户端（App）在设置里填入本服务的地址，例如 http://192.168.1.10:3726/rikkahub.json，
// 就会定期拉取这里维护的配置并合并进本地设置。
//
// 启动：node tools/config-server/server.mjs
// 环境变量：
//   PORT        监听端口，默认 3726
//   HOST        监听地址，默认 0.0.0.0（允许局域网内手机访问）
//   CONFIG      配置文件路径，默认 .local/config/rikkahub.json

import crypto from "node:crypto";
import http from "node:http";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, "../..");

const PORT = Number(process.env.PORT ?? 3726);
const HOST = process.env.HOST ?? "0.0.0.0";
const CONFIG_PATH = path.resolve(
  process.env.CONFIG ?? path.join(ROOT, ".local/config/rikkahub.json"),
);
const USERS_PATH = path.resolve(
  process.env.USERS ?? path.join(ROOT, ".local/config/users.json"),
);

const SCHEMA_VERSION = 1;
const PROVIDER_TYPES = ["openai", "google", "claude"];
const MCP_TYPES = ["sse", "streamable_http"];
const MAX_LOG = 200;
/** 用户识别码位数 */
const USER_CODE_LENGTH = 6;
const USER_CODE_PATTERN = new RegExp(`^\\d{${USER_CODE_LENGTH}}$`);
const TRUST_PROXY = process.env.TRUST_PROXY === "1" || process.env.TRUST_PROXY === "true";

const ADMIN_PASSWORD_PATH = path.resolve(
  process.env.ADMIN_PASSWORD_FILE ?? path.join(path.dirname(CONFIG_PATH), "admin-password.txt"),
);

/** 管理页的登录密码，首次启动自动生成并写到 .local/config/admin-password.txt */
let adminPassword = process.env.ADMIN_PASSWORD ?? null;

/** 按 IP 记录识别码试错次数，防止有人把 6 位码枚举出来 */
const authFailures = new Map();
const MAX_FAILS_PER_HOUR = 20;
const FAIL_WINDOW_MS = 60 * 60 * 1000;
const MAX_FAILURE_ENTRIES = 5000;

/** 最近请求日志，给管理页看谁在下发 */
const logs = [];

function log(entry) {
  logs.push({ time: new Date().toISOString(), ...entry });
  while (logs.length > MAX_LOG) logs.shift();
}

async function loadAdminPassword() {
  if (adminPassword) return adminPassword;
  try {
    adminPassword = (await fs.readFile(ADMIN_PASSWORD_PATH, "utf8")).trim();
  } catch {
    adminPassword = crypto.randomBytes(9).toString("base64url");
    await fs.mkdir(path.dirname(ADMIN_PASSWORD_PATH), { recursive: true });
    await fs.writeFile(ADMIN_PASSWORD_PATH, `${adminPassword}\n`, { mode: 0o600 });
  }
  return adminPassword;
}

/** 管理页和后台接口用 HTTP Basic 认证 */
function isAuthorized(req) {
  const header = req.headers.authorization ?? "";
  if (!header.startsWith("Basic ")) return false;
  const decoded = Buffer.from(header.slice(6), "base64").toString("utf8");
  const index = decoded.indexOf(":");
  const password = index >= 0 ? decoded.slice(index + 1) : "";
  const given = Buffer.from(password);
  const expected = Buffer.from(adminPassword);
  return given.length === expected.length && crypto.timingSafeEqual(given, expected);
}

function clientIp(req) {
  if (TRUST_PROXY) {
    const forwarded = req.headers["x-forwarded-for"];
    const first = Array.isArray(forwarded) ? forwarded[0] : forwarded?.split(",")[0];
    if (first?.trim()) return first.trim();
  }
  return req.socket.remoteAddress ?? "-";
}

function failureState(ip) {
  const state = authFailures.get(ip);
  if (!state) return null;
  const now = Date.now();
  if ((state.until && state.until < now) || (!state.until && now - state.since > FAIL_WINDOW_MS)) {
    authFailures.delete(ip);
    return null;
  }
  return state;
}

function recordAuthFailure(ip) {
  const now = Date.now();
  const state = failureState(ip) ?? { count: 0, since: now, until: 0 };
  state.count += 1;
  if (state.count >= MAX_FAILS_PER_HOUR) {
    state.until = now + FAIL_WINDOW_MS;
  }
  if (authFailures.size >= MAX_FAILURE_ENTRIES && !authFailures.has(ip)) {
    for (const [key, value] of authFailures) {
      if ((value.until && value.until < now) || (!value.until && now - value.since > FAIL_WINDOW_MS)) {
        authFailures.delete(key);
      }
    }
    if (authFailures.size >= MAX_FAILURE_ENTRIES) {
      authFailures.delete(authFailures.keys().next().value);
    }
  }
  authFailures.set(ip, state);
}

function isBlocked(ip) {
  const state = failureState(ip);
  return Boolean(state?.until && state.until > Date.now());
}

function emptyConfig() {
  return {
    schemaVersion: SCHEMA_VERSION,
    version: 0,
    providers: [],
    assistants: [],
    mcpServers: [],
  };
}

async function readConfig() {
  try {
    const text = await fs.readFile(CONFIG_PATH, "utf8");
    const parsed = JSON.parse(text);
    return { ...emptyConfig(), ...parsed };
  } catch (error) {
    if (error.code === "ENOENT") return emptyConfig();
    throw error;
  }
}

async function readUsers() {
  try {
    const text = await fs.readFile(USERS_PATH, "utf8");
    const parsed = JSON.parse(text);
    return parsed && typeof parsed === "object" ? parsed : {};
  } catch (error) {
    if (error.code === "ENOENT") return {};
    throw error;
  }
}

async function writeJsonAtomic(filePath, data) {
  await fs.mkdir(path.dirname(filePath), { recursive: true });
  // 使用唯一临时文件名避免并发写入互相覆盖，权限 0600 保护其中的 API Key 和 MCP 密钥
  const tmp = `${filePath}.${process.pid}.${crypto.randomBytes(4).toString("hex")}.tmp`;
  try {
    await fs.writeFile(tmp, `${JSON.stringify(data, null, 2)}\n`, { encoding: "utf8", mode: 0o600 });
    await fs.rename(tmp, filePath);
  } catch (error) {
    await fs.unlink(tmp).catch(() => {});
    throw error;
  }
}

async function writeUsers(users) {
  await writeJsonAtomic(USERS_PATH, users);
}

/**
 * 把某个用户的覆盖配置套到基础配置上。
 *
 * 覆盖按条目粒度生效：用户配置里写了 "mcpServers.internal-search.headers"，
 * 就只替换那个 MCP 服务的请求头，其他字段保持基础配置的样子。
 */
function applyUserOverrides(config, user) {
  const result = JSON.parse(JSON.stringify(config));
  const overrides = user?.overrides ?? {};
  for (const [section, entries] of Object.entries(overrides)) {
    if (!Array.isArray(result[section])) continue;
    for (const [key, patch] of Object.entries(entries ?? {})) {
      const target = result[section].find((item) => item.key === key);
      if (target) Object.assign(target, patch);
    }
  }
  return result;
}

/**
 * 生成一个没被用过的用户识别码（使用加密安全随机数）。
 */
function generateUserCode(users) {
  const min = 10 ** (USER_CODE_LENGTH - 1);
  const max = 10 ** USER_CODE_LENGTH;
  for (let attempt = 0; attempt < 100; attempt++) {
    const code = String(crypto.randomInt(min, max));
    if (!Object.hasOwn(users, code)) return code;
  }
  return null;
}

async function writeConfig(config) {
  await writeJsonAtomic(CONFIG_PATH, config);
}

/**
 * 按协议白名单裁剪字段。
 *
 * 后台可能存着协议升级前的旧字段（比如助手以前有 temperature），
 * 留着不管会一直跟着下发，白占地方也让客户端看着莫名其妙。
 */
function sanitize(config) {
  const pick = (source, keys) =>
    Object.fromEntries(keys.filter((key) => source[key] !== undefined).map((key) => [key, source[key]]));

  const headers = (list) =>
    (list ?? []).map((header) => pick(header, ["name", "value"]));

  return {
    schemaVersion: config.schemaVersion,
    version: config.version,
    providers: (config.providers ?? []).map((provider) => ({
      ...pick(provider, ["key", "locked", "type", "name", "enabled", "baseUrl", "apiKey"]),
      customHeaders: headers(provider.customHeaders),
      models: (provider.models ?? []).map((model) => ({
        ...pick(model, ["key", "modelId", "displayName", "enabled", "builtInSearch"]),
        abilities: (model.abilities ?? []).filter((ability) =>
          ["tool", "reasoning"].includes(ability),
        ),
      })),
    })),
    assistants: (config.assistants ?? []).map((assistant) =>
      pick(assistant, [
        "key",
        "locked",
        "name",
        "systemPrompt",
        "enableWebSearch",
        "messageTemplate",
        "streamOutput",
        "background",
        "backgroundOpacity",
        "useGradientBackground",
        "allowConversationSystemPrompt",
        "providerKey",
        "modelKey",
        "mcpServerKeys",
      ]),
    ),
    mcpServers: (config.mcpServers ?? []).map((mcp) => ({
      ...pick(mcp, ["key", "locked", "type", "name", "enabled", "url"]),
      headers: headers(mcp.headers),
    })),
    defaults: sanitizeDefaults(config.defaults),
  };
}

function sanitizeDefaults(defaults) {
  const result = {};
  for (const slot of ["chatModel", "fastModel", "translateModel", "ocrModel"]) {
    const ref = defaults?.[slot];
    if (ref && ref.providerKey && ref.modelKey) {
      result[slot] = { providerKey: ref.providerKey, modelKey: ref.modelKey };
    }
  }
  return result;
}

/**
 * 校验配置是否符合客户端协议。
 *
 * 服务端替客户端做校验是有价值的：一份引用断裂或者字段缺失的配置下发下去，
 * 客户端要么直接丢弃整份配置，要么生成一堆坏条目。
 */
function validate(config) {
  const errors = [];
  if (config.schemaVersion !== SCHEMA_VERSION) {
    errors.push(`schemaVersion 必须是 ${SCHEMA_VERSION}，当前是 ${config.schemaVersion}`);
  }
  if (!Number.isInteger(config.version) || config.version < 0) {
    errors.push("version 必须是非负整数");
  }

  const providerKeys = new Set();
  const modelKeys = new Set();
  for (const [index, provider] of (config.providers ?? []).entries()) {
    const at = `providers[${index}]`;
    if (!provider.key) errors.push(`${at}.key 不能为空`);
    else if (providerKeys.has(provider.key)) errors.push(`${at}.key 重复：${provider.key}`);
    else providerKeys.add(provider.key);
    if (!PROVIDER_TYPES.includes(provider.type)) {
      errors.push(`${at}.type 只能是 ${PROVIDER_TYPES.join(" / ")}`);
    }
    if (!provider.name) errors.push(`${at}.name 不能为空`);
    for (const [modelIndex, model] of (provider.models ?? []).entries()) {
      const modelAt = `${at}.models[${modelIndex}]`;
      if (!model.key) errors.push(`${modelAt}.key 不能为空`);
      if (!model.modelId) errors.push(`${modelAt}.modelId 不能为空`);
      for (const ability of model.abilities ?? []) {
        if (!["tool", "reasoning"].includes(ability)) {
          errors.push(`${modelAt}.abilities 只能是 tool / reasoning`);
        }
      }
      const fullKey = `${provider.key}/${model.key}`;
      if (modelKeys.has(fullKey)) errors.push(`${modelAt}.key 在同一个提供商下重复：${model.key}`);
      modelKeys.add(fullKey);
    }
  }

  const mcpKeys = new Set();
  for (const [index, mcp] of (config.mcpServers ?? []).entries()) {
    const at = `mcpServers[${index}]`;
    if (!mcp.key) errors.push(`${at}.key 不能为空`);
    else if (mcpKeys.has(mcp.key)) errors.push(`${at}.key 重复：${mcp.key}`);
    else mcpKeys.add(mcp.key);
    if (!MCP_TYPES.includes(mcp.type)) {
      errors.push(`${at}.type 只能是 ${MCP_TYPES.join(" / ")}`);
    }
    if (!mcp.url) errors.push(`${at}.url 不能为空`);
  }

  const assistantKeys = new Set();
  for (const [index, assistant] of (config.assistants ?? []).entries()) {
    const at = `assistants[${index}]`;
    if (!assistant.key) errors.push(`${at}.key 不能为空`);
    else if (assistantKeys.has(assistant.key)) errors.push(`${at}.key 重复：${assistant.key}`);
    else assistantKeys.add(assistant.key);
    if (!assistant.name) errors.push(`${at}.name 不能为空`);
    if (assistant.providerKey && !providerKeys.has(assistant.providerKey)) {
      errors.push(`${at}.providerKey 指向了不存在的提供商：${assistant.providerKey}`);
    }
    if (assistant.modelKey) {
      const owned =
        assistant.providerKey &&
        (config.providers ?? []).some(
          (provider) =>
            provider.key === assistant.providerKey &&
            (provider.models ?? []).some((model) => model.key === assistant.modelKey),
        );
      if (!owned) {
        errors.push(`${at}.modelKey 没有对应到 ${assistant.providerKey ?? "（未指定提供商）"} 下的模型`);
      }
    }
    for (const mcpKey of assistant.mcpServerKeys ?? []) {
      if (!mcpKeys.has(mcpKey)) {
        errors.push(`${at}.mcpServerKeys 指向了不存在的 MCP 服务：${mcpKey}`);
      }
    }
  }

  // 默认模型槽位指向的提供商和模型必须存在
  for (const [slot, ref] of Object.entries(config.defaults ?? {})) {
    const provider = (config.providers ?? []).find((item) => item.key === ref?.providerKey);
    if (!provider) {
      errors.push(`defaults.${slot} 指向了不存在的提供商：${ref?.providerKey}`);
      continue;
    }
    if (!(provider.models ?? []).some((model) => model.key === ref.modelKey)) {
      errors.push(`defaults.${slot} 指向了 ${provider.key} 下不存在的模型：${ref.modelKey}`);
    }
  }

  return errors;
}

/**
 * 探测一个 MCP 服务是否可用。
 *
 * streamable_http：发一个 MCP initialize，能拿到 JSON-RPC 结果就算通。
 * sse：建立 SSE 连接，拿到 event-stream 响应头就算通。
 */
async function probeMcp({ type, url, headers }) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 12000);
  const headerMap = { Accept: "application/json, text/event-stream" };
  for (const header of headers ?? []) {
    if (header?.name) headerMap[header.name] = header.value ?? "";
  }
  try {
    if (!url) return { ok: false, error: "没有填写地址" };
    if (type === "sse") {
      const response = await fetch(url, { headers: headerMap, signal: controller.signal });
      const contentType = response.headers.get("content-type") ?? "";
      // 只校验响应头，立即释放 SSE 长连接避免连接泄漏
      response.body?.cancel().catch(() => {});
      if (!response.ok) {
        return { ok: false, status: response.status, error: `HTTP ${response.status}` };
      }
      if (!contentType.includes("text/event-stream")) {
        return { ok: false, status: response.status, error: `响应不是 SSE：${contentType || "未知类型"}` };
      }
      return { ok: true, status: response.status, detail: "SSE 连接已建立" };
    }

    const response = await fetch(url, {
      method: "POST",
      headers: { ...headerMap, "Content-Type": "application/json" },
      signal: controller.signal,
      body: JSON.stringify({
        jsonrpc: "2.0",
        id: 1,
        method: "initialize",
        params: {
          protocolVersion: "2025-06-18",
          capabilities: {},
          clientInfo: { name: "rikkahub-config-server", version: "1.0.0" },
        },
      }),
    });
    const text = await response.text();
    if (!response.ok) {
      return { ok: false, status: response.status, error: `HTTP ${response.status}：${text.slice(0, 200)}` };
    }
    // 响应可能是 JSON，也可能是 SSE 里的 data 行
    const payload = text
      .split("\n")
      .filter((line) => line.startsWith("data:"))
      .map((line) => line.slice(5).trim())
      .find(Boolean) ?? text;
    let parsed = null;
    try {
      parsed = JSON.parse(payload);
    } catch {
      return { ok: false, status: response.status, error: `响应不是 JSON：${text.slice(0, 200)}` };
    }
    if (parsed?.error) {
      return { ok: false, status: response.status, error: parsed.error.message ?? "MCP 返回错误" };
    }
    const server = parsed?.result?.serverInfo;
    return {
      ok: true,
      status: response.status,
      detail: server ? `${server.name ?? "MCP"} ${server.version ?? ""}`.trim() : "initialize 成功",
    };
  } catch (error) {
    return {
      ok: false,
      error: error.name === "AbortError" ? "连接超时" : error.message,
    };
  } finally {
    clearTimeout(timer);
  }
}

function sendJson(res, status, body) {
  const text = JSON.stringify(body, null, 2);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(text),
    "Cache-Control": "no-store",
  });
  res.end(text);
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on("data", (chunk) => {
      size += chunk.length;
      if (size > 4 * 1024 * 1024) {
        reject(new Error("请求体太大"));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    req.on("error", reject);
  });
}

const server = http.createServer(async (req, res) => {
  const started = Date.now();
  const url = new URL(req.url ?? "/", `http://${req.headers.host ?? "localhost"}`);
  const ip = clientIp(req);
  let status = 200;
  let failure = null;

  try {
    // 图标随便看；下发接口用识别码鉴权；其余（管理页、后台接口）都要密码
    const isPublicAsset =
      url.pathname === "/logo.png" || url.pathname === "/favicon.ico";
    const isClientEndpoint = url.pathname === "/rikkahub.json";
    if (!isPublicAsset && !isClientEndpoint && !isAuthorized(req)) {
      status = 401;
      res.writeHead(401, {
        "WWW-Authenticate": 'Basic realm="RikkaHub Config", charset="UTF-8"',
        "Content-Type": "text/plain; charset=utf-8",
      });
      res.end("需要登录");
      return;
    }

    if (req.method === "GET" && (url.pathname === "/" || url.pathname === "/index.html")) {
      const html = await fs.readFile(path.join(HERE, "index.html"), "utf8");
      res.writeHead(200, {
        "Content-Type": "text/html; charset=utf-8",
        "Content-Length": Buffer.byteLength(html),
        "Cache-Control": "no-store",
      });
      res.end(html);
    } else if (req.method === "GET" && url.pathname === "/rikkahub.json") {
      // 客户端拉取配置的唯一入口。必须带有效的用户识别码，否则一律拒绝：
      // 配置里有 API Key，不能谁扫到地址就能拿走
      if (isBlocked(ip)) {
        status = 429;
        sendJson(res, 429, { error: "识别码试错次数过多，请稍后再试" });
        return;
      }
      const userCode = (url.searchParams.get("user") ?? "").trim();
      const users = await readUsers();
      // 必须严格校验格式并用 Object.hasOwn，防止传入 toString/__proto__ 等原型属性绕过鉴权
      const user =
        USER_CODE_PATTERN.test(userCode) && Object.hasOwn(users, userCode) ? users[userCode] : null;
      if (!user) {
        recordAuthFailure(ip);
        status = 401;
        sendJson(res, 401, {
          error: userCode ? "用户识别码无效" : "缺少用户识别码",
        });
        return;
      }
      authFailures.delete(ip);
      const base = await readConfig();
      const config = applyUserOverrides(base, user);
      // 基础配置和用户覆盖各自递增版本号，累加后仍然单调递增
      config.version = base.version + (Number(user.version) || 0);
      const text = `${JSON.stringify(config, null, 2)}\n`;
      res.writeHead(200, {
        "Content-Type": "application/json; charset=utf-8",
        "Content-Length": Buffer.byteLength(text),
        ETag: `"v${config.version}"`,
        "Cache-Control": "no-store",
      });
      res.end(text);
    } else if (req.method === "GET" && url.pathname === "/favicon.ico") {
      const icon = await fs.readFile(path.join(ROOT, "app/src/main/res/mipmap-xxxhdpi/ic_launcher.png"));
      res.writeHead(200, {
        "Content-Type": "image/png",
        "Content-Length": icon.length,
        "Cache-Control": "no-cache",
      });
      res.end(icon);
    } else if (req.method === "GET" && url.pathname === "/logo.png") {
      const icon = await fs.readFile(path.join(ROOT, "app/src/main/res/mipmap-xxxhdpi/ic_launcher.png"));
      res.writeHead(200, {
        "Content-Type": "image/png",
        "Content-Length": icon.length,
        "Cache-Control": "no-cache",
      });
      res.end(icon);
    } else if (req.method === "GET" && url.pathname === "/api/config") {
      sendJson(res, 200, await readConfig());
    } else if (req.method === "GET" && url.pathname === "/api/status") {
      const config = await readConfig();
      sendJson(res, 200, {
        configPath: CONFIG_PATH,
        version: config.version,
        schemaVersion: config.schemaVersion,
        providers: config.providers.length,
        assistants: config.assistants.length,
        mcpServers: config.mcpServers.length,
        endpoint: "/rikkahub.json",
      });
    } else if (req.method === "POST" && url.pathname === "/api/mcp/test") {
      const body = await readBody(req);
      let parsed;
      try {
        parsed = JSON.parse(body);
      } catch (error) {
        status = 400;
        sendJson(res, 400, { error: `JSON 解析失败：${error.message}` });
        return;
      }
      const result = await probeMcp(parsed ?? {});
      status = result.ok ? 200 : 502;
      sendJson(res, status, result);
    } else if (req.method === "GET" && url.pathname === "/api/users") {
      const users = await readUsers();
      const base = await readConfig();
      sendJson(res, 200, {
        baseVersion: base.version,
        users: Object.entries(users).map(([code, user]) => ({
          code,
          name: user.name ?? "",
          version: Number(user.version) || 0,
          overrides: user.overrides ?? {},
        })),
      });
    } else if (req.method === "PUT" && url.pathname === "/api/users") {
      const body = await readBody(req);
      let parsed;
      try {
        parsed = JSON.parse(body);
      } catch (error) {
        status = 400;
        sendJson(res, 400, { error: `JSON 解析失败：${error.message}` });
        return;
      }
      const users = Array.isArray(parsed.users) ? parsed.users : [];
      const errors = [];
      const codes = new Set();
      for (const [index, user] of users.entries()) {
        const code = String(user.code ?? "").trim();
        if (!USER_CODE_PATTERN.test(code)) {
          errors.push(`users[${index}].code 必须是 ${USER_CODE_LENGTH} 位数字`);
          continue;
        }
        if (codes.has(code)) {
          errors.push(`users[${index}].code 重复：${code}`);
          continue;
        }
        codes.add(code);
      }
      if (errors.length > 0) {
        status = 400;
        failure = errors.join("; ");
        sendJson(res, 400, { error: "用户校验未通过", errors });
        return;
      }
      const current = await readUsers();
      const next = {};
      for (const user of users) {
        const code = String(user.code).trim();
        const previous = current[code];
        // 请求头留空表示沿用基础配置，不算覆盖
        const overrides = {};
        const mcpOverrides = {};
        for (const [mcpKey, patch] of Object.entries(user.overrides?.mcpServers ?? {})) {
          const headers = patch?.headers ?? [];
          if (headers.length === 0) continue;
          mcpOverrides[mcpKey] = { headers };
        }
        if (Object.keys(mcpOverrides).length > 0) overrides.mcpServers = mcpOverrides;
        // 用户配置也带版本号，用户改了自己的密钥之后版本要涨
        const changed =
          JSON.stringify(previous?.overrides ?? {}) !== JSON.stringify(overrides);
        next[code] = {
          name: String(user.name ?? "").trim(),
          version: changed ? (Number(previous?.version) || 0) + 1 : Number(previous?.version) || 0,
          overrides,
        };
      }
      await writeUsers(next);
      sendJson(res, 200, { saved: true, users: Object.keys(next).length });
    } else if (req.method === "POST" && url.pathname === "/api/users/generate") {
      const users = await readUsers();
      const code = generateUserCode(users);
      if (!code) {
        status = 500;
        sendJson(res, 500, { error: "生成用户识别码失败，请重试" });
        return;
      }
      users[code] = { name: "", version: 0, overrides: {} };
      await writeUsers(users);
      sendJson(res, 200, { code });
    } else if (req.method === "GET" && url.pathname === "/api/logs") {
      sendJson(res, 200, logs.slice(-50).reverse());
    } else if (req.method === "PUT" && url.pathname === "/api/config") {
      const body = await readBody(req);
      let parsed;
      try {
        parsed = JSON.parse(body);
      } catch (error) {
        status = 400;
        sendJson(res, 400, { error: `JSON 解析失败：${error.message}` });
        return;
      }
      const candidate = sanitize({ ...emptyConfig(), ...parsed });
      const errors = validate(candidate);
      if (errors.length > 0) {
        status = 400;
        failure = errors.join("; ");
        sendJson(res, 400, { error: "配置校验未通过", errors });
        return;
      }
      const current = await readConfig();
      // 保存即发布：版本号单调递增，客户端只在版本变大时才应用
      candidate.version = Math.max(current.version + 1, Number(candidate.version) || 0);
      await writeConfig(candidate);
      sendJson(res, 200, { saved: true, version: candidate.version });
    } else if (req.method === "POST" && url.pathname === "/api/config/bump") {
      const current = await readConfig();
      current.version += 1;
      await writeConfig(current);
      sendJson(res, 200, { version: current.version });
    } else {
      status = 404;
      sendJson(res, 404, { error: "没有这个接口" });
    }
  } catch (error) {
    status = 500;
    sendJson(res, 500, { error: error.message });
  } finally {
    log({
      method: req.method,
      path: url.pathname,
      ip,
      status,
      ms: Date.now() - started,
      ...(failure ? { error: failure } : {}),
    });
  }
});

const generatedPassword = !process.env.ADMIN_PASSWORD && !adminPassword;
await loadAdminPassword();

server.listen(PORT, HOST, () => {
  const addresses = Object.values(os.networkInterfaces())
    .flat()
    .filter((item) => item && item.family === "IPv4" && !item.internal)
    .map((item) => item.address);
  console.log("远程配置后台已启动");
  console.log(`  管理页:   http://127.0.0.1:${PORT}/`);
  console.log(`  登录密码: ${adminPassword}`);
  if (generatedPassword) {
    console.log(`            （已保存到 ${ADMIN_PASSWORD_PATH}）`);
  }
  console.log(`  下发地址: http://127.0.0.1:${PORT}/rikkahub.json`);
  for (const address of addresses) {
    console.log(`  局域网:   http://${address}:${PORT}/rikkahub.json`);
  }
  console.log(`  配置文件: ${CONFIG_PATH}`);
  console.log("按 Ctrl+C 停止");
});
