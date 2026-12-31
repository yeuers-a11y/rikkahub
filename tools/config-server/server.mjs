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
import {
  ADMIN_SESSION_COOKIE,
  DEFAULT_SESSION_TTL_DAYS,
  buildClearSessionCookie,
  buildOtpAuthUri,
  buildSessionCookie,
  decodeBase32,
  formatBase32ForDisplay,
  generateTotpSecret,
  isSecureRequest,
  parseCookies,
  renderQrSvg,
  signSessionToken,
  verifySameOriginCsrf,
  verifySessionToken,
  verifyTotpCode,
} from "./auth.mjs";
import {
  createSkillStore,
  discoverSkillsFromFiles,
  extractTarGz,
  extractZip,
  fetchGitHubArchive,
  MAX_ARCHIVE_BYTES,
  parseGitHubUrl,
  validateSkillName,
} from "./skills.mjs";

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
const SKILLS_DIR = path.resolve(
  process.env.SKILLS_DIR ?? path.join(path.dirname(CONFIG_PATH), "skills"),
);
const skillStore = createSkillStore(SKILLS_DIR);

/** 导入扫描暂存（扫描预览 → 勾选安装两步之间暂存文件，避免把二进制文件传回浏览器） */
const skillScans = new Map();
const SKILL_SCAN_TTL_MS = 15 * 60 * 1000;
const MAX_SKILL_SCANS = 10;

function putSkillScan(scan) {
  const now = Date.now();
  for (const [id, item] of skillScans) {
    if (now - item.createdAt > SKILL_SCAN_TTL_MS) skillScans.delete(id);
  }
  while (skillScans.size >= MAX_SKILL_SCANS) {
    skillScans.delete(skillScans.keys().next().value);
  }
  const scanId = crypto.randomBytes(12).toString("hex");
  skillScans.set(scanId, { ...scan, createdAt: now });
  return scanId;
}

function getSkillScan(scanId) {
  const item = skillScans.get(scanId);
  if (!item) return null;
  if (Date.now() - item.createdAt > SKILL_SCAN_TTL_MS) {
    skillScans.delete(scanId);
    return null;
  }
  return item;
}
/**
 * 作废的识别码。
 *
 * 管理员在管理页删掉一个用户，那个码就作废了：以后不会再被生成出来发给别人。
 * 不记下来的话，删掉的码会回到「空闲」池，可能被重新发给另一个人——
 * 手上还留着旧码的人就能拉到新同事的配置。存在用户表旁边的一个单独文件里。
 */
const REVOKED_CODES_PATH = path.join(path.dirname(USERS_PATH), "revoked-codes.json");
/** 作废码最多留多少个，超了丢最旧的，避免文件无限增长 */
const MAX_REVOKED_CODES = 500;

const SCHEMA_VERSION = 1;
const MAX_ON_DEMAND_THRESHOLD = 10000;
/** 大工具输出进索引的字符数阈值范围，和客户端的钳制范围一致 */
const MIN_CONTEXT_INDEX_THRESHOLD = 2048;
const MAX_CONTEXT_INDEX_THRESHOLD = 262144;
/** MCP 工具调用超时（秒）的范围，和客户端 McpToolTimeouts 的钳制范围一致 */
const MIN_MCP_TOOL_IDLE_TIMEOUT = 10;
const MAX_MCP_TOOL_IDLE_TIMEOUT = 3600;
const MAX_MCP_TOOL_MAX_TIMEOUT = 86400;
const DEFAULT_TOOL_HARNESS = {
  onDemandTools: true,
  onDemandThreshold: 8,
  codeMode: true,
  contextIndex: true,
  contextIndexThreshold: 16384,
  mcpToolIdleTimeoutSeconds: 120,
  mcpToolMaxTimeoutSeconds: 1800,
};
const PROVIDER_TYPES = ["openai", "google", "claude"];
const MCP_TYPES = ["sse", "streamable_http"];
/** 工作区类型：目前只有 SSH 远程工作区 */
const WORKSPACE_TYPES = ["ssh"];
/** SSH 认证方式 */
const SSH_AUTH_TYPES = ["password", "private_key"];
/**
 * 远程子目录的命名方式。
 * - code：只认识别码（默认），保证目录唯一且不会撞名
 * - name：用户名 + 识别码，好认一点
 */
const WORKSPACE_DIR_NAMING = ["code", "name"];
/** 条目 key 的字符集：前端用 "." 和 "|" 拼表单路径，key 里不能出现这些分隔符 */
const KEY_PATTERN = /^[A-Za-z0-9_-]{1,64}$/;
const MAX_LOG = 200;
/** 用户识别码位数 */
const USER_CODE_LENGTH = 6;
const USER_CODE_PATTERN = new RegExp(`^\\d{${USER_CODE_LENGTH}}$`);
/**
 * 可信反向代理的地址列表。
 *
 * 只有请求来自这些地址时，才采信 X-Forwarded-For 里的客户端 IP。
 * 不能只用一个 TRUST_PROXY 布尔开关：那等于无条件相信任何人都能伪造的请求头，
 * 限流键被换掉，限流就形同虚设，6 位码可以直接枚举。
 * 反代有多层时把每一层的地址都列进来。
 */
const TRUSTED_PROXIES = new Set(
  (process.env.TRUSTED_PROXIES ??
    // 兼容旧的 TRUST_PROXY 开关：穿透工具一般从本机回环连进来，
    // 只信任回环，不信任任何公网来源
    (process.env.TRUST_PROXY === "1" || process.env.TRUST_PROXY === "true"
      ? "127.0.0.1,::1"
      : ""))
    .split(",")
    .map((item) => item.trim())
    .filter(Boolean),
);

const ADMIN_PASSWORD_PATH = path.resolve(
  process.env.ADMIN_PASSWORD_FILE ?? path.join(path.dirname(CONFIG_PATH), "admin-password.txt"),
);
const ADMIN_AUTH_PATH = path.resolve(
  process.env.ADMIN_AUTH_FILE ?? path.join(path.dirname(CONFIG_PATH), "admin-auth.json"),
);
const ENV_TOTP_SECRET = (process.env.ADMIN_TOTP_SECRET ?? "").trim() || null;
const ADMIN_TOTP_ISSUER = (process.env.ADMIN_TOTP_ISSUER ?? "RikkaHub").trim() || "RikkaHub";
const ADMIN_TOTP_ACCOUNT = (process.env.ADMIN_TOTP_ACCOUNT ?? "admin").trim() || "admin";

/** 管理页的初始登录密码：仅在尚未启用 TOTP 时生效，启用 TOTP 后彻底停用 */
let adminPassword = process.env.ADMIN_PASSWORD ?? null;
/** 管理页持久化认证状态（会话密钥、会话代数、已吊销会话与 TOTP 配置） */
let adminAuthState = null;
/** 串行化认证状态写盘，避免同一 30 秒时间步的 TOTP 在并发请求中被重复消费 */
let authWriteQueue = Promise.resolve();
/** 后台绑定 TOTP 时的临时待确认密钥（仅驻留内存，确认后才落盘激活） */
let pendingTotpSetup = null;
const PENDING_TOTP_TTL_MS = 15 * 60 * 1000;
const MAX_REVOKED_SESSIONS = 50;

/**
 * 识别码试错次数，防止有人把 6 位码枚举出来。
 *
 * 分两层：
 * - 按 IP 计数：挡住同一个来源的暴力尝试
 * - 全局计数：不依赖任何客户端可控的输入，伪造 X-Forwarded-For 也逃不掉
 *
 * 全局层才是对抗枚举的主力：6 位码的取值空间是 900000（首位不能是 0），
 * 全局每小时限 N 次意味着枚举完至少要 900000/N 小时（N=1000 时约 37 天）。
 *
 * 两层都只统计「无效尝试」。拿着有效码的正常用户不受任何计数影响。
 */
const authFailures = new Map();
const MAX_FAILS_PER_HOUR = 20;
/** 全局每小时失败上限，所有来源加起来算 */
const MAX_GLOBAL_FAILS_PER_HOUR = 1000;
const FAIL_WINDOW_MS = 60 * 60 * 1000;
const MAX_FAILURE_ENTRIES = 5000;

/** 全局失败计数：{ count, since } */
let globalFailures = { count: 0, since: Date.now() };

/**
 * 管理后台登录限流（同时防单 IP 与分布式多 IP 枚举 6 位 TOTP）：
 * - 单 IP：15 分钟内连续错 5 次即临时封禁 15 分钟
 * - 全局：15 分钟内所有来源累计错 15 次即触发全局冷却 15 分钟
 */
const adminAuthFailures = new Map();
const MAX_ADMIN_FAILS_PER_WINDOW = 5;
const MAX_GLOBAL_ADMIN_FAILS_PER_WINDOW = 15;
const ADMIN_FAIL_WINDOW_MS = 15 * 60 * 1000;
let globalAdminAuthFailures = { count: 0, since: Date.now(), until: 0 };

/**
 * 识别码有效期。
 *
 * 码值不变（用户仍然只记 6 位），到期时间随每次同步自动顺延：
 * - CODE_TTL_DAYS：一次续期给多久
 * - CODE_RENEW_BEFORE_DAYS：剩余不足这么多天时才续，避免每次拉取都写盘
 * - CODE_HARD_MAX_DAYS：从签发算起最多能续到多久，到点必须由管理员重新签发
 *
 * 它限制的是「码泄漏后还能用多久」和「离职/丢设备后遗留凭据的寿命」，
 * 不负责防枚举——枚举由上面的全局失败预算兜住。
 */
const DAY_MS = 24 * 60 * 60 * 1000;
const positiveDays = (value, fallback) => {
  const number = Number(value);
  return Number.isFinite(number) && number > 0 ? number : fallback;
};
const CODE_TTL_DAYS = positiveDays(process.env.CODE_TTL_DAYS, 90);
const CODE_RENEW_BEFORE_DAYS = Math.min(
  positiveDays(process.env.CODE_RENEW_BEFORE_DAYS, 30),
  CODE_TTL_DAYS,
);
const CODE_HARD_MAX_DAYS = Math.max(
  positiveDays(process.env.CODE_HARD_MAX_DAYS, 365),
  CODE_TTL_DAYS,
);
/** 管理后台登录后免重复验证的天数（默认 30 天，支持随时手动退出或下线全部设备） */
const ADMIN_SESSION_TTL_DAYS = positiveDays(
  process.env.ADMIN_SESSION_TTL_DAYS,
  DEFAULT_SESSION_TTL_DAYS,
);
const ADMIN_SESSION_TTL_SECONDS = Math.floor(ADMIN_SESSION_TTL_DAYS * 24 * 60 * 60);
/** 同一用户 lastUsedAt 的写盘间隔，避免每次拉取都落盘 */
const USAGE_WRITE_INTERVAL_MS = 60 * 60 * 1000;

/** 最近请求日志，给管理页看谁在下发 */
const SERVER_STARTED_AT = Date.now();
const logs = [];

function log(entry) {
  const record = { time: new Date().toISOString(), ...entry };
  logs.push(record);
  while (logs.length > MAX_LOG) logs.shift();
  // 错误也要打到终端，否则出问题时只能翻管理页
  if (record.level === "error") console.error(`[${record.time}] ${record.message}`);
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

function defaultAdminAuth() {
  return {
    schemaVersion: 1,
    sessionSecret: crypto.randomBytes(32).toString("hex"),
    sessionGeneration: 1,
    revokedSessions: {},
    totp: {
      enabled: false,
      secret: null,
      issuer: ADMIN_TOTP_ISSUER,
      account: ADMIN_TOTP_ACCOUNT,
      enabledAt: null,
      lastUsedStep: null,
    },
  };
}

function pruneRevokedSessions(raw, nowMs = Date.now()) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return {};
  const entries = Object.entries(raw)
    .filter(([sid, expMs]) => typeof sid === "string" && sid && Number.isFinite(expMs) && expMs > nowMs)
    .sort((a, b) => b[1] - a[1])
    .slice(0, MAX_REVOKED_SESSIONS);
  return Object.fromEntries(entries);
}

function normalizeAdminAuth(raw) {
  const base = defaultAdminAuth();
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return base;
  const sessionSecret =
    typeof raw.sessionSecret === "string" && raw.sessionSecret.length >= 32
      ? raw.sessionSecret
      : base.sessionSecret;
  const sessionGeneration =
    Number.isInteger(raw.sessionGeneration) && raw.sessionGeneration >= 1
      ? raw.sessionGeneration
      : 1;
  const rawTotp = raw.totp && typeof raw.totp === "object" ? raw.totp : {};
  const secret =
    typeof rawTotp.secret === "string" && rawTotp.secret.trim() ? rawTotp.secret.trim().toUpperCase() : null;
  const enabled = Boolean(rawTotp.enabled && secret);
  return {
    schemaVersion: 1,
    sessionSecret,
    sessionGeneration,
    revokedSessions: pruneRevokedSessions(raw.revokedSessions),
    totp: {
      enabled,
      secret: enabled ? secret : null,
      issuer:
        typeof rawTotp.issuer === "string" && rawTotp.issuer.trim()
          ? rawTotp.issuer.trim()
          : ADMIN_TOTP_ISSUER,
      account:
        typeof rawTotp.account === "string" && rawTotp.account.trim()
          ? rawTotp.account.trim()
          : ADMIN_TOTP_ACCOUNT,
      enabledAt: enabled && typeof rawTotp.enabledAt === "string" ? rawTotp.enabledAt : null,
      lastUsedStep:
        Number.isInteger(rawTotp.lastUsedStep) && rawTotp.lastUsedStep >= 0
          ? rawTotp.lastUsedStep
          : null,
    },
  };
}

async function loadAdminAuth() {
  if (ENV_TOTP_SECRET) {
    // 提前校验环境变量里的 Base32 密钥，写错时启动即失败而不是线上永远登不进去
    decodeBase32(ENV_TOTP_SECRET);
  }
  try {
    const text = await fs.readFile(ADMIN_AUTH_PATH, "utf8");
    const parsed = JSON.parse(text);
    const normalized = normalizeAdminAuth(parsed);
    if (normalized.totp.enabled) {
      decodeBase32(normalized.totp.secret);
    }
    adminAuthState = normalized;
    return adminAuthState;
  } catch (error) {
    if (error?.code !== "ENOENT") {
      // 文件存在却损坏时禁止静默回退到无 TOTP 状态，避免安全降级
      throw new Error(`读取管理认证文件失败（${ADMIN_AUTH_PATH}）：${error.message}`);
    }
    const fresh = defaultAdminAuth();
    await writeJsonAtomic(ADMIN_AUTH_PATH, fresh);
    adminAuthState = fresh;
    return adminAuthState;
  }
}

function updateAuthSerialized(mutator) {
  const run = authWriteQueue.then(async () => {
    const current = adminAuthState ?? (await loadAdminAuth());
    const draft = JSON.parse(JSON.stringify(current));
    const result = await mutator(draft);
    if (result && result.persist) {
      const normalized = normalizeAdminAuth(draft);
      await writeJsonAtomic(ADMIN_AUTH_PATH, normalized);
      adminAuthState = normalized;
    }
    return result;
  });
  authWriteQueue = run.catch(() => {});
  return run;
}

function isTotpActive() {
  return Boolean(ENV_TOTP_SECRET || (adminAuthState?.totp?.enabled && adminAuthState?.totp?.secret));
}

function activeTotpSecret() {
  if (ENV_TOTP_SECRET) return ENV_TOTP_SECRET;
  return adminAuthState?.totp?.enabled ? adminAuthState.totp.secret : null;
}

function verifyStaticPassword(inputPassword) {
  if (!adminPassword || typeof inputPassword !== "string") return false;
  const given = Buffer.from(inputPassword, "utf8");
  const expected = Buffer.from(adminPassword, "utf8");
  return given.length === expected.length && crypto.timingSafeEqual(given, expected);
}

function authenticateAdminSession(req, nowMs = Date.now()) {
  if (!adminAuthState) return null;
  const cookies = parseCookies(req.headers.cookie);
  const token = cookies[ADMIN_SESSION_COOKIE];
  if (!token) return null;
  const verified = verifySessionToken(token, adminAuthState.sessionSecret, {
    expectedGen: adminAuthState.sessionGeneration,
    revokedSessions: adminAuthState.revokedSessions,
    nowMs,
  });
  if (!verified.valid) return null;
  // TOTP 一旦启用（包含通过环境变量启用），旧密码签发的会话立即失效
  if (isTotpActive() && verified.payload.m !== "totp") {
    return null;
  }
  return verified.payload;
}

function issueSessionCookie(req, method, nowMs = Date.now()) {
  const iat = Math.floor(nowMs / 1000);
  const exp = iat + ADMIN_SESSION_TTL_SECONDS;
  const sid = crypto.randomBytes(16).toString("hex");
  const token = signSessionToken(
    { sid, gen: adminAuthState.sessionGeneration, method, iat, exp },
    adminAuthState.sessionSecret,
  );
  return {
    sid,
    cookie: buildSessionCookie(token, {
      maxAgeSeconds: ADMIN_SESSION_TTL_SECONDS,
      secure: isSecureRequest(req, TRUSTED_PROXIES),
    }),
  };
}

function globalAdminFailureState(now = Date.now()) {
  if (
    (globalAdminAuthFailures.until && globalAdminAuthFailures.until <= now) ||
    (!globalAdminAuthFailures.until && now - globalAdminAuthFailures.since > ADMIN_FAIL_WINDOW_MS)
  ) {
    globalAdminAuthFailures = { count: 0, since: now, until: 0 };
  }
  return globalAdminAuthFailures;
}

function adminFailureState(ip, now = Date.now()) {
  const state = adminAuthFailures.get(ip);
  if (!state) return null;
  if (
    (state.until && state.until <= now) ||
    (!state.until && now - state.since > ADMIN_FAIL_WINDOW_MS)
  ) {
    adminAuthFailures.delete(ip);
    return null;
  }
  return state;
}

function isAdminRateLimited(ip, now = Date.now()) {
  const globalState = globalAdminFailureState(now);
  if (globalState.until && globalState.until > now) return true;
  const state = adminFailureState(ip, now);
  return Boolean(state && state.until && state.until > now);
}

/** 记一次管理登录试错，返回是否仍在限额内（false 表示单 IP 或全局已被临时封禁） */
function chargeAdminAuthFailure(ip, now = Date.now()) {
  const globalState = globalAdminFailureState(now);
  if (globalState.until && globalState.until > now) {
    return false;
  }
  const state = adminFailureState(ip, now) ?? { count: 0, since: now, until: 0 };
  if (state.until && state.until > now) {
    adminAuthFailures.set(ip, state);
    return false;
  }
  state.count += 1;
  if (state.count >= MAX_ADMIN_FAILS_PER_WINDOW) {
    state.until = now + ADMIN_FAIL_WINDOW_MS;
  }
  globalState.count += 1;
  if (globalState.count >= MAX_GLOBAL_ADMIN_FAILS_PER_WINDOW) {
    globalState.until = now + ADMIN_FAIL_WINDOW_MS;
  }
  if (adminAuthFailures.size >= MAX_FAILURE_ENTRIES && !adminAuthFailures.has(ip)) {
    for (const [key, value] of adminAuthFailures) {
      if (
        (value.until && value.until <= now) ||
        (!value.until && now - value.since > ADMIN_FAIL_WINDOW_MS)
      ) {
        adminAuthFailures.delete(key);
      }
    }
    if (adminAuthFailures.size >= MAX_FAILURE_ENTRIES) {
      adminAuthFailures.delete(adminAuthFailures.keys().next().value);
    }
  }
  adminAuthFailures.set(ip, state);
  return state.until === 0 && globalState.until === 0;
}

function clearAdminAuthFailure(ip) {
  adminAuthFailures.delete(ip);
}

function resetAdminAuthFailures() {
  adminAuthFailures.clear();
  globalAdminAuthFailures = { count: 0, since: Date.now(), until: 0 };
}

/**
 * 取客户端 IP，用于限流。
 *
 * 只有当直连来源本身是可信反代时才采信 X-Forwarded-For；
 * 否则一律用 socket 地址，防止攻击者靠伪造请求头绕过限流。
 */
function clientIp(req) {
  // Node 在双栈监听下会把回环报成 ::ffff:127.0.0.1，统一去掉前缀再比对
  const peer = (req.socket.remoteAddress ?? "-").replace(/^::ffff:/, "");
  if (TRUSTED_PROXIES.size > 0 && TRUSTED_PROXIES.has(peer)) {
    const forwarded = forwardedIp(req.headers["x-forwarded-for"]);
    if (forwarded) return forwarded;
  }
  return peer;
}

/**
 * 从 X-Forwarded-For 里取真正要限流的地址。
 *
 * 从右往左数、跳过可信代理，取第一个不可信地址：右侧是最近一跳代理写入的，
 * 左侧是客户端自己填的。取最左侧的话，`X-Forwarded-For: 随机IP, 真实IP`
 * 就能让每个请求都算成一个新来源，限流形同虚设。
 */
function forwardedIp(value, trusted = TRUSTED_PROXIES) {
  const list = (Array.isArray(value) ? value.join(",") : (value ?? ""))
    .split(",")
    .map((i) => i.trim().replace(/^::ffff:/, ""))
    .filter(Boolean);
  for (let i = list.length - 1; i >= 0; i--) {
    if (!trusted.has(list[i])) return list[i];
  }
  // 整条链都是可信代理：说明客户端自己就是代理，退回最左侧
  return list[0] ?? null;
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

/**
 * 记一次无效尝试（识别码不存在或格式不对），返回是否还允许继续试。
 *
 * 检查和扣减必须放在同一个同步块里：中间一旦跨 await，同一批并发请求会拿着
 * 旧计数一起通过检查，限流就被冲掉了。
 *
 * 只统计无效尝试。拿着有效码的正常用户完全不受计数影响——
 * 既不会被别人刷爆限流连累（NAT 后面一个人输错就封全段），
 * 也不会因为偶尔输错一次就被挡住。
 */
function chargeInvalidAttempt(ip) {
  const now = Date.now();
  const state = failureState(ip) ?? { count: 0, since: now, until: 0 };
  if (state.until && state.until > now) {
    // 这个来源已经被封了
    authFailures.set(ip, state);
    return false;
  }
  if (now - globalFailures.since > FAIL_WINDOW_MS) {
    globalFailures = { count: 0, since: now };
  }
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
  if (globalFailures.count >= MAX_GLOBAL_FAILS_PER_HOUR) {
    // 全局预算用完：不再放行新的无效尝试，直到窗口过去
    return false;
  }
  globalFailures.count += 1;
  return true;
}

/** 当前限流状态，给 /api/status 看 */
function rateLimitSnapshot() {
  const now = Date.now();
  // 窗口已经过了但还没人来触发重置，这里按「已重置」报，不然看到的数字是过期的
  const windowExpired = now - globalFailures.since > FAIL_WINDOW_MS;
  let blockedIps = 0;
  for (const state of authFailures.values()) {
    if (state.until && state.until > now) blockedIps += 1;
  }
  return {
    globalFailureCount: windowExpired ? 0 : globalFailures.count,
    globalFailureLimit: MAX_GLOBAL_FAILS_PER_HOUR,
    globalFailureWindowResetsAt: new Date(
      (windowExpired ? now : globalFailures.since) + FAIL_WINDOW_MS,
    ).toISOString(),
    blockedIpCount: blockedIps,
  };
}

function emptyConfig() {
  return {
    schemaVersion: SCHEMA_VERSION,
    version: 0,
    providers: [],
    assistants: [],
    mcpServers: [],
    workspaces: [],
    skills: [],
    toolHarness: { ...DEFAULT_TOOL_HARNESS },
  };
}

/** 键名排序后再序列化，用于「内容有没有真的变」这类比较 */
function stableStringify(value) {
  if (Array.isArray(value)) return `[${value.map(stableStringify).join(",")}]`;
  if (value && typeof value === "object") {
    return `{${Object.keys(value)
      .sort()
      .map((key) => `${JSON.stringify(key)}:${stableStringify(value[key])}`)
      .join(",")}}`;
  }
  return JSON.stringify(value);
}

/** 最近一次成功读到的配置，磁盘文件坏掉时用它兜底 */
let lastGoodConfig = null;

/**
 * 读磁盘上的配置。
 *
 * 文件被手改坏了（JSON 语法错误）不能让整个服务挂掉：下发接口和管理页都依赖它，
 * 一份坏文件会让所有人都拉不到配置。这里退回上一份可用副本并记一条日志。
 */
/** strict=true 给写入链用，含义同 readUsers：文件坏了又没有上一份时拒绝写入，免得用空配置覆盖原文件 */
async function readConfig({ strict = false } = {}) {
  try {
    const text = await fs.readFile(CONFIG_PATH, "utf8");
    const parsed = JSON.parse(text);
    lastGoodConfig = { ...emptyConfig(), ...parsed };
    // 文件里的 workspaces / skills 可能被手改成 null 或对象，这里统一成数组
    lastGoodConfig.workspaces = Array.isArray(lastGoodConfig.workspaces)
      ? lastGoodConfig.workspaces
      : [];
    lastGoodConfig.skills = Array.isArray(lastGoodConfig.skills)
      ? lastGoodConfig.skills
      : [];
    // 地址里的空白字符是脏数据，顺手清掉再往外用（见 normalizeMcpUrl）
    lastGoodConfig.mcpServers = normalizeMcpServers(lastGoodConfig.mcpServers);
    // 深拷贝返回，避免调用方就地修改污染内存兜底副本
    return JSON.parse(JSON.stringify(lastGoodConfig));
  } catch (error) {
    if (error.code === "ENOENT") return emptyConfig();
    if (!lastGoodConfig && strict) {
      log({ level: "error", message: `配置文件读取失败，且没有可用的上一份配置：${error.message}` });
      const refused = new Error(
        `配置文件 ${CONFIG_PATH} 无法读取（${error.message}），为避免覆盖已拒绝写入，请先修复该文件`,
      );
      refused.status = 500;
      throw refused;
    }
    log({ level: "error", message: `配置文件读取失败，已退回上一份可用配置：${error.message}` });
    // 深拷贝，避免调用方（bump 等）就地修改把兜底副本也改掉
    return lastGoodConfig ? JSON.parse(JSON.stringify(lastGoodConfig)) : emptyConfig();
  }
}

/**
 * 串行写配置文件：先读磁盘、再改、再写，并同步 published/ 技能目录，
 * 避免并发保存、版本号递增或技能更新互相覆盖，也防止写盘失败污染 lastGoodConfig。
 * mutator 返回 false 表示无需落盘；返回对象时用该对象覆盖写入；否则写入就地修改后的 current。
 */
let configWriteChain = Promise.resolve();
function updateConfigSerialized(mutator) {
  const run = configWriteChain.then(async () => {
    const current = await readConfig({ strict: true });
    const outcome = await mutator(current);
    if (outcome === false) return null;
    const next = outcome && typeof outcome === "object" ? outcome : current;
    await writeConfig(next);
    lastGoodConfig = JSON.parse(JSON.stringify(next));
    await syncPublishedSkillsForConfig(next);
    return next;
  });
  configWriteChain = run.catch((error) => {
    log({ level: "error", message: `配置文件写入失败：${error.message}` });
  });
  return run;
}

/** 最近一次成功读到的用户表，磁盘文件坏掉时用它兜底（否则所有人都拉不到配置） */
let lastGoodUsers = null;

/**
 * 读用户表。
 *
 * strict=true 给写入链用：文件存在但读不出来（手改出语法错误、权限不对）且内存里没有上一份时直接抛错，
 * 拒绝这次写入。否则会把 {} 当成用户表，改完写回去，把还能修好的原文件整个覆盖掉、所有识别码失效。
 * 只读场景（鉴权、列表）仍退回 {}，不让服务直接挂掉。
 */
async function readUsers({ strict = false } = {}) {
  try {
    const text = await fs.readFile(USERS_PATH, "utf8");
    const parsed = JSON.parse(text);
    lastGoodUsers = parsed && typeof parsed === "object" ? parsed : {};
    // 深拷贝返回，避免校验失败回滚时已就地修改污染内存兜底副本
    return JSON.parse(JSON.stringify(lastGoodUsers));
  } catch (error) {
    if (error.code === "ENOENT") {
      // 文件整个不见了（比如被误删）：继续用上一份，别让所有人瞬间拿到 401
      // 还把失败次数打满，把自己锁在外面
      if (!lastGoodUsers) return {};
      log({ level: "error", message: "用户文件不存在，继续使用内存里的上一份" });
      return JSON.parse(JSON.stringify(lastGoodUsers));
    }
    if (!lastGoodUsers) {
      log({ level: "error", message: `用户文件读取失败，且没有可用的上一份数据：${error.message}` });
      if (strict) {
        const refused = new Error(
          `用户文件 ${USERS_PATH} 无法读取（${error.message}），为避免覆盖已拒绝写入，请先修复该文件`,
        );
        refused.status = 500;
        throw refused;
      }
      return {};
    }
    log({ level: "error", message: `用户文件读取失败，已退回上一份可用数据：${error.message}` });
    return JSON.parse(JSON.stringify(lastGoodUsers));
  }
}

/**
 * 串行写用户表：先读磁盘、再改、再写，避免两个并发请求各自基于旧快照写回，把对方的更新覆盖掉。
 * 传进来的 mutator 就地修改用户对象，返回 false 表示没有变化、不需要落盘。
 */
let usersWriteChain = Promise.resolve();
function updateUsersSerialized(mutator) {
  const run = usersWriteChain.then(async () => {
    const users = await readUsers({ strict: true });
    // mutator 可以是异步的：作废表要在链里读，才能和删除操作排在同一条序列上
    const outcome = await mutator(users);
    if (outcome === false) return;
    // 作废记录和用户表在同一条链里写：两个并发删除不会互相覆盖作废记录
    if (outcome && Array.isArray(outcome.revoked) && outcome.revoked.length > 0) {
      const revoked = await readRevokedCodes();
      await writeRevokedCodes([...revoked, ...outcome.revoked]);
    }
    await writeUsers(users);
    lastGoodUsers = JSON.parse(JSON.stringify(users));
  });
  // 链本身要能继续跑，但这次失败必须交给调用方：
  // 默默吞掉的话，保存失败也会回一句「保存成功」，用户还以为改好了
  usersWriteChain = run.catch((error) => {
    log({ level: "error", message: `用户文件写入失败：${error.message}` });
  });
  return run;
}

/** 解析用户的识别码有效期，缺失字段按「未设置」处理 */
function codeState(user, now = Date.now()) {
  const issuedAt = user?.codeIssuedAt ? Date.parse(user.codeIssuedAt) : null;
  const expiresAt = user?.codeExpiresAt ? Date.parse(user.codeExpiresAt) : null;
  return {
    issuedAt: Number.isFinite(issuedAt) ? issuedAt : null,
    expiresAt: Number.isFinite(expiresAt) ? expiresAt : null,
    expired: Number.isFinite(expiresAt) && expiresAt <= now,
  };
}

/**
 * 续期与使用记录。
 *
 * 每次成功拉取调用一次：记录最后使用时间；剩余有效期不足续期窗口时把到期时间往后推，
 * 但不超过签发起算的硬上限。返回 true 表示用户对象被改过、需要落盘。
 */
function touchUser(user, ip, now = Date.now()) {
  const before = stableStringify(user);
  const state = codeState(user, now);
  if (state.issuedAt === null) {
    user.codeIssuedAt = new Date(now).toISOString();
  }
  const issuedAt = state.issuedAt ?? now;
  // 剩余不足 CODE_RENEW_BEFORE_DAYS 天才续期。
  // 写错成 (TTL - RENEW_BEFORE) 的话，实际是剩余不足 60 天就续，和文档说的 30 天对不上
  const renewThreshold = now + CODE_RENEW_BEFORE_DAYS * DAY_MS;
  if (state.expiresAt === null || state.expiresAt < renewThreshold) {
    const hardMax = issuedAt + CODE_HARD_MAX_DAYS * DAY_MS;
    const next = Math.min(now + CODE_TTL_DAYS * DAY_MS, hardMax);
    if (state.expiresAt === null || next > state.expiresAt) {
      user.codeExpiresAt = new Date(next).toISOString();
    }
  }
  const lastUsed = user.lastUsedAt ? Date.parse(user.lastUsedAt) : 0;
  if (!Number.isFinite(lastUsed) || now - lastUsed > USAGE_WRITE_INTERVAL_MS) {
    user.lastUsedAt = new Date(now).toISOString();
  }
  if (ip && user.lastIp !== ip) user.lastIp = ip;
  return stableStringify(user) !== before;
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
 * 把名字压成能当目录名的一串。
 *
 * 只留 ASCII 字母数字和 .-_，其余（中文、空格）换成下划线。
 * 全是非 ASCII 时返回空字符串：调用方据此退回识别码。
 */
function slugify(value) {
  return String(value ?? "")
    .trim()
    .replace(/[^\w.-]+/g, "_")
    .replace(/^[._-]+|[._-]+$/g, "");
}

/**
 * 给一个工作区算出这个用户的远程目录。
 *
 * 后台只配一个根目录（remoteRoot），子目录由服务端按用户分：
 * 大家都连同一台机器，共用一个目录就会互相覆盖对方写的文件。
 * 目录名默认用识别码（唯一且不会撞名），也可以用「用户名-识别码」好认一点。
 */
function resolveRemoteDir(workspace, userCode, userName) {
  const root = String(workspace?.remoteRoot ?? "").trim().replace(/\/+$/, "") || "/";
  const naming = workspace?.remoteDirNaming ?? "code";
  const slug = slugify(userName);
  // 名字全是中文之类压不出可用字符时退回识别码，保证目录还是唯一的
  const segment = naming === "name" && slug ? `${slug}-${userCode}` : userCode;
  return root === "/" ? `/${segment}` : `${root}/${segment}`;
}

/**
 * 把每个工作区的远程目录写进下发的配置里。
 *
 * 客户端拿到的是最终目录，不用自己拼——拼的规则只有服务端知道，
 * 客户端再拼一遍容易和服务端算的不一致。
 */
function assignWorkspaceDirs(config, userCode, userName, base) {
  const baseByKey = new Map((base?.workspaces ?? []).map((item) => [item.key, item]));
  for (const workspace of config.workspaces ?? []) {
    // 主机、端口、根目录这些是公司统一的东西，即使用户覆盖里带了也不认
    const original = baseByKey.get(workspace.key);
    if (original) {
      workspace.host = original.host;
      workspace.port = original.port;
      workspace.remoteRoot = original.remoteRoot;
      workspace.remoteDirNaming = original.remoteDirNaming ?? "code";
      if (original.remoteSkillsDir) workspace.remoteSkillsDir = original.remoteSkillsDir;
      else delete workspace.remoteSkillsDir;
    }
    workspace.remoteDir = resolveRemoteDir(workspace, userCode, userName);
  }
  return config;
}

/**
 * 生成一个没被用过的用户识别码（使用加密安全随机数）。
 *
 * 已经发给过人的码（包括被管理员删掉、已经作废的）都不会再发出去：
 * 同一个码在两个用户之间流转，等于把一个人的配置送给了另一个。
 */
function generateUserCode(users, revoked = []) {
  const min = 10 ** (USER_CODE_LENGTH - 1);
  const max = 10 ** USER_CODE_LENGTH;
  const used = new Set([...Object.keys(users), ...revoked]);
  for (let attempt = 0; attempt < 100; attempt++) {
    const code = String(crypto.randomInt(min, max));
    if (!used.has(code)) return code;
  }
  return null;
}

/** 读作废码列表 */
async function readRevokedCodes() {
  try {
    const text = await fs.readFile(REVOKED_CODES_PATH, "utf8");
    const parsed = JSON.parse(text);
    if (!Array.isArray(parsed)) return [];
    return parsed.map((code) => String(code)).filter((code) => USER_CODE_PATTERN.test(code));
  } catch (error) {
    if (error.code === "ENOENT") return [];
    log({ level: "error", message: `作废码文件读取失败：${error.message}` });
    return [];
  }
}

/** 写作废码列表，只保留最近的 MAX_REVOKED_CODES 个 */
async function writeRevokedCodes(codes) {
  await writeJsonAtomic(REVOKED_CODES_PATH, [...new Set(codes)].slice(-MAX_REVOKED_CODES));
}

async function writeConfig(config) {
  await writeJsonAtomic(CONFIG_PATH, config);
}

/**
 * 去掉 URL 里的空白字符。
 *
 * MCP 地址通常是从聊天窗口里复制粘贴的，粘贴时常会带上空格和换行
 * （例如把 `?key=abc` 粘成 `?key= abc`）。这些空白会被编码成 %20 发出去，
 * 服务端收到的是一个错的 key，表现是「连接正常，但一个工具都没有」——
 * 高德地图就是这样：key 后面多一个空格，tools/list 返回空列表。
 */
function normalizeMcpUrl(url) {
  return String(url ?? "").replace(/\s+/g, "");
}

/** 把一组 MCP 条目里的地址都规范化，脏数据只改 url 字段本身 */
function normalizeMcpServers(servers) {
  if (!Array.isArray(servers)) return servers;
  return servers.map((mcp) => {
    if (!mcp || typeof mcp !== "object" || typeof mcp.url !== "string") return mcp;
    const url = normalizeMcpUrl(mcp.url);
    return url === mcp.url ? mcp : { ...mcp, url };
  });
}

/**
 * 按协议白名单裁剪字段。
 *
 * 后台可能存着协议升级前的旧字段（比如助手以前有 temperature），
 * 留着不管会一直跟着下发，白占地方也让客户端看着莫名其妙。
 */
function sanitize(config) {
  // 客户端传来的字段不保证是数组/对象，这里统一兜底，避免 .map 抛异常变成 500
  const list = (value) => (Array.isArray(value) ? value : []);
  const pick = (source, keys) =>
    Object.fromEntries(
      keys
        .filter((key) => source && typeof source === "object" && source[key] !== undefined)
        .map((key) => [key, source[key]]),
    );

  const headers = (value) => list(value).map((header) => pick(header, ["name", "value"]));
  const workspaces = list(config.workspaces).map((workspace) => sanitizeWorkspace(workspace));
  // 助手没指定工作区时，默认用第一个启用的下发工作区
  const defaultWorkspaceKey = workspaces.find((workspace) => workspace.enabled !== false)?.key ?? null;

  return {
    schemaVersion: config.schemaVersion,
    version: config.version,
    providers: list(config.providers).map((provider) => ({
      ...pick(provider, ["key", "locked", "type", "name", "enabled", "baseUrl", "apiKey"]),
      customHeaders: headers(provider.customHeaders),
      models: list(provider.models).map((model) => ({
        ...pick(model, ["key", "modelId", "displayName", "enabled", "builtInSearch"]),
        abilities: list(model.abilities).filter((ability) =>
          ["tool", "reasoning"].includes(ability),
        ),
      })),
    })),
    assistants: list(config.assistants).map((assistant) => {
      const picked = pick(assistant, [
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
        "workspaceKey",
      ]);
      // 空字符串和没填一样：都按「用第一个启用的工作区」处理
      if (!picked.workspaceKey) {
        if (defaultWorkspaceKey) picked.workspaceKey = defaultWorkspaceKey;
        else delete picked.workspaceKey;
      }
      return picked;
    }),
    mcpServers: list(config.mcpServers).map((mcp) => {
      const item = {
        ...pick(mcp, ["key", "locked", "type", "name", "enabled", "url"]),
        // 地址里的空白字符会被编码成 %20 发出去，key 之类的东西就废了
        url: normalizeMcpUrl(mcp?.url),
        headers: headers(mcp.headers),
      };
      // enabledTools 存在（数组）时表示白名单模式，仅启用列表里的工具；缺省/null 表示启用全部工具
      if (Array.isArray(mcp?.enabledTools)) {
        item.enabledTools = [...new Set(mcp.enabledTools.map((t) => String(t ?? "").trim()).filter(Boolean))];
      }
      return item;
    }),
    workspaces,
    skills: list(config.skills).map((skill) => ({
      ...pick(skill, ["name", "locked", "enabled", "sha256", "size", "downloadPath"]),
    })),
    defaults: sanitizeDefaults(config.defaults),
    toolHarness: sanitizeToolHarness(config.toolHarness),
  };
}

/**
 * 裁剪一个工作区条目的字段。
 *
 * remoteDir 不在白名单里：远程目录由服务端按用户分配，
 * 管理员在后台手填的目录只会被忽略（协议里根本没有这个字段）。
 */
function sanitizeWorkspace(workspace) {
  const pick = (source, keys) =>
    Object.fromEntries(
      keys
        .filter((key) => source && typeof source === "object" && source[key] !== undefined)
        .map((key) => [key, source[key]]),
    );
  const hostKey = (value) => {
    if (!value || typeof value !== "object") return undefined;
    const result = pick(value, ["type", "key"]);
    return result.type !== undefined || result.key !== undefined ? result : undefined;
  };
  const jumpHost = workspace?.jumpHost;
  const result = {
    ...pick(workspace, [
      "key",
      "locked",
      "enabled",
      "name",
      "type",
      "host",
      "port",
      "username",
      "authType",
      "password",
      "privateKey",
      "passphrase",
      "remoteRoot",
      "remoteDirNaming",
      "remoteSkillsDir",
    ]),
  };
  const key = hostKey(workspace?.hostKey);
  if (key) result.hostKey = key;
  if (jumpHost && typeof jumpHost === "object") {
    result.jumpHost = {
      ...pick(jumpHost, [
        "host",
        "port",
        "username",
        "authType",
        "password",
        "privateKey",
        "passphrase",
      ]),
    };
    const jumpKey = hostKey(jumpHost.hostKey);
    if (jumpKey) result.jumpHost.hostKey = jumpKey;
  }
  return result;
}

function sanitizeDefaults(defaults) {
  const result = {};
  for (const slot of ["chatModel", "fastModel", "translateModel", "ocrModel"]) {
    const ref = defaults?.[slot];
    if (ref && ref.providerKey && ref.modelKey) {
      result[slot] = { providerKey: ref.providerKey, modelKey: ref.modelKey };
    }
  }
  if (Array.isArray(defaults?.fallbackChatModels)) {
    const seen = new Set();
    if (result.chatModel) {
      seen.add(`${result.chatModel.providerKey}/${result.chatModel.modelKey}`);
    }
    const cleaned = [];
    for (const ref of defaults.fallbackChatModels) {
      if (!ref || !ref.providerKey || !ref.modelKey) continue;
      const key = `${ref.providerKey}/${ref.modelKey}`;
      if (seen.has(key)) continue;
      seen.add(key);
      cleaned.push({ providerKey: ref.providerKey, modelKey: ref.modelKey });
    }
    if (cleaned.length > 0) {
      result.fallbackChatModels = cleaned;
    }
  }
  return result;
}

function sanitizeToolHarness(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    return { ...DEFAULT_TOOL_HARNESS };
  }
  // 不把字符串 "false" 等非布尔值强转为 Boolean，保留原值交由 validate 拦截
  return {
    onDemandTools: raw.onDemandTools === undefined ? DEFAULT_TOOL_HARNESS.onDemandTools : raw.onDemandTools,
    onDemandThreshold:
      raw.onDemandThreshold === undefined || raw.onDemandThreshold === null
        ? DEFAULT_TOOL_HARNESS.onDemandThreshold
        : raw.onDemandThreshold,
    codeMode: raw.codeMode === undefined ? DEFAULT_TOOL_HARNESS.codeMode : raw.codeMode,
    contextIndex: raw.contextIndex === undefined ? DEFAULT_TOOL_HARNESS.contextIndex : raw.contextIndex,
    contextIndexThreshold:
      raw.contextIndexThreshold === undefined || raw.contextIndexThreshold === null
        ? DEFAULT_TOOL_HARNESS.contextIndexThreshold
        : raw.contextIndexThreshold,
    mcpToolIdleTimeoutSeconds:
      raw.mcpToolIdleTimeoutSeconds === undefined || raw.mcpToolIdleTimeoutSeconds === null
        ? DEFAULT_TOOL_HARNESS.mcpToolIdleTimeoutSeconds
        : raw.mcpToolIdleTimeoutSeconds,
    mcpToolMaxTimeoutSeconds:
      raw.mcpToolMaxTimeoutSeconds === undefined || raw.mcpToolMaxTimeoutSeconds === null
        ? DEFAULT_TOOL_HARNESS.mcpToolMaxTimeoutSeconds
        : raw.mcpToolMaxTimeoutSeconds,
  };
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

  // key 会被前端用 "." 和 "|" 拼成表单路径，也会出现在 GET /rikkahub.json?user= 之类的查询里；
  // 含分隔符会让管理页改错地方且不报错，所以这里限制成安全字符集
  const keyError = (at, key) =>
    key && !KEY_PATTERN.test(key) ? `${at}.key 只能包含字母、数字、下划线和连字符：${key}` : null;

  const providerKeys = new Set();
  const modelKeys = new Set();
  for (const [index, provider] of (config.providers ?? []).entries()) {
    const at = `providers[${index}]`;
    if (!provider.key) errors.push(`${at}.key 不能为空`);
    else if (providerKeys.has(provider.key)) errors.push(`${at}.key 重复：${provider.key}`);
    else providerKeys.add(provider.key);
    const pk = keyError(at, provider.key);
    if (pk) errors.push(pk);
    if (!PROVIDER_TYPES.includes(provider.type)) {
      errors.push(`${at}.type 只能是 ${PROVIDER_TYPES.join(" / ")}`);
    }
    if (!provider.name) errors.push(`${at}.name 不能为空`);
    for (const [modelIndex, model] of (provider.models ?? []).entries()) {
      const modelAt = `${at}.models[${modelIndex}]`;
      if (!model.key) errors.push(`${modelAt}.key 不能为空`);
      const mk = keyError(modelAt, model.key);
      if (mk) errors.push(mk);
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
    const mk = keyError(at, mcp.key);
    if (mk) errors.push(mk);
    if (!MCP_TYPES.includes(mcp.type)) {
      errors.push(`${at}.type 只能是 ${MCP_TYPES.join(" / ")}`);
    }
    if (!mcp.url) errors.push(`${at}.url 不能为空`);
    else if (!/^https?:\/\//i.test(mcp.url)) {
      errors.push(`${at}.url 必须以 http:// 或 https:// 开头`);
    }
    if (mcp.enabledTools !== undefined && mcp.enabledTools !== null) {
      if (!Array.isArray(mcp.enabledTools)) {
        errors.push(`${at}.enabledTools 必须是字符串数组`);
      } else if (mcp.enabledTools.some((t) => typeof t !== "string" || !t.trim())) {
        errors.push(`${at}.enabledTools 里不能有空工具名`);
      }
    }
  }

  // 工作区的 key 先收齐，助手要引用它们
  const workspaceKeys = new Set(
    (config.workspaces ?? []).map((workspace) => workspace.key).filter(Boolean),
  );

  const assistantKeys = new Set();
  for (const [index, assistant] of (config.assistants ?? []).entries()) {
    const at = `assistants[${index}]`;
    if (!assistant.key) errors.push(`${at}.key 不能为空`);
    else if (assistantKeys.has(assistant.key)) errors.push(`${at}.key 重复：${assistant.key}`);
    else assistantKeys.add(assistant.key);
    const ak = keyError(at, assistant.key);
    if (ak) errors.push(ak);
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
    if (assistant.workspaceKey && !workspaceKeys.has(assistant.workspaceKey)) {
      errors.push(`${at}.workspaceKey 指向了不存在的工作区：${assistant.workspaceKey}`);
    }
  }

  // 默认模型槽位指向的提供商和模型必须存在
  for (const [slot, ref] of Object.entries(config.defaults ?? {})) {
    if (slot === "fallbackChatModels") {
      if (!Array.isArray(ref)) {
        errors.push("defaults.fallbackChatModels 必须是模型引用数组");
        continue;
      }
      for (const [idx, item] of ref.entries()) {
        const provider = (config.providers ?? []).find((p) => p.key === item?.providerKey);
        if (!provider) {
          errors.push(`defaults.fallbackChatModels[${idx}] 指向了不存在的提供商：${item?.providerKey}`);
          continue;
        }
        if (!(provider.models ?? []).some((model) => model.key === item.modelKey)) {
          errors.push(`defaults.fallbackChatModels[${idx}] 指向了 ${provider.key} 下不存在的模型：${item.modelKey}`);
        }
      }
      continue;
    }
    const provider = (config.providers ?? []).find((item) => item.key === ref?.providerKey);
    if (!provider) {
      errors.push(`defaults.${slot} 指向了不存在的提供商：${ref?.providerKey}`);
      continue;
    }
    if (!(provider.models ?? []).some((model) => model.key === ref.modelKey)) {
      errors.push(`defaults.${slot} 指向了 ${provider.key} 下不存在的模型：${ref.modelKey}`);
    }
  }

  const seenWorkspaceKeys = new Set();
  for (const [index, workspace] of (config.workspaces ?? []).entries()) {
    const at = `workspaces[${index}]`;
    if (!workspace.key) errors.push(`${at}.key 不能为空`);
    else if (seenWorkspaceKeys.has(workspace.key)) {
      errors.push(`${at}.key 重复：${workspace.key}`);
    } else seenWorkspaceKeys.add(workspace.key);
    const wk = keyError(at, workspace.key);
    if (wk) errors.push(wk);
    if (!WORKSPACE_TYPES.includes(workspace.type)) {
      errors.push(`${at}.type 只能是 ${WORKSPACE_TYPES.join(" / ")}`);
    }
    if (!workspace.name) errors.push(`${at}.name 不能为空`);
    if (!workspace.host) errors.push(`${at}.host 不能为空`);
    if (!workspace.username) errors.push(`${at}.username 不能为空`);
    if (!Number.isInteger(workspace.port) || workspace.port < 1 || workspace.port > 65535) {
      errors.push(`${at}.port 必须是 1-65535 的整数`);
    }
    errors.push(...validateSshAuth(at, workspace));
    if (!workspace.remoteRoot) errors.push(`${at}.remoteRoot 不能为空`);
    else if (!workspace.remoteRoot.startsWith("/")) {
      errors.push(`${at}.remoteRoot 必须是绝对路径（以 / 开头）`);
    }
    if (workspace.remoteSkillsDir && !String(workspace.remoteSkillsDir).startsWith("/")) {
      errors.push(`${at}.remoteSkillsDir 必须是绝对路径（以 / 开头）`);
    }
    if (
      workspace.remoteDirNaming &&
      !WORKSPACE_DIR_NAMING.includes(workspace.remoteDirNaming)
    ) {
      errors.push(`${at}.remoteDirNaming 只能是 ${WORKSPACE_DIR_NAMING.join(" / ")}`);
    }
    errors.push(...validateHostKey(`${at}.hostKey`, workspace.hostKey));
    if (workspace.jumpHost) {
      const jump = workspace.jumpHost;
      const jat = `${at}.jumpHost`;
      if (!jump.host) errors.push(`${jat}.host 不能为空`);
      if (!jump.username) errors.push(`${jat}.username 不能为空`);
      if (!Number.isInteger(jump.port) || jump.port < 1 || jump.port > 65535) {
        errors.push(`${jat}.port 必须是 1-65535 的整数`);
      }
      errors.push(...validateSshAuth(jat, jump));
      errors.push(...validateHostKey(`${jat}.hostKey`, jump.hostKey));
    }
  }

  const seenSkillNames = new Set();
  for (const [index, skill] of (config.skills ?? []).entries()) {
    const at = `skills[${index}]`;
    const nameError = validateSkillName(skill?.name);
    if (nameError) errors.push(`${at}.name 无效：${nameError}`);
    else if (seenSkillNames.has(skill.name)) errors.push(`${at}.name 重复：${skill.name}`);
    else seenSkillNames.add(skill.name);
    if (skill?.downloadPath && (typeof skill.downloadPath !== "string" || skill.downloadPath.includes(".."))) {
      errors.push(`${at}.downloadPath 无效`);
    }
  }

  if (config.toolHarness !== undefined) {
    const th = config.toolHarness;
    if (!th || typeof th !== "object" || Array.isArray(th)) {
      errors.push("toolHarness 必须是对象");
    } else {
      if (typeof th.onDemandTools !== "boolean") {
        errors.push("toolHarness.onDemandTools 必须是布尔值");
      }
      if (
        !Number.isInteger(th.onDemandThreshold) ||
        th.onDemandThreshold < 0 ||
        th.onDemandThreshold > MAX_ON_DEMAND_THRESHOLD
      ) {
        errors.push(`toolHarness.onDemandThreshold 必须是 0-${MAX_ON_DEMAND_THRESHOLD} 的整数`);
      }
      if (typeof th.codeMode !== "boolean") {
        errors.push("toolHarness.codeMode 必须是布尔值");
      }
      // 新增字段：老配置里没有时由 sanitize 补默认值，这里只校验写了的值
      if (th.contextIndex !== undefined && typeof th.contextIndex !== "boolean") {
        errors.push("toolHarness.contextIndex 必须是布尔值");
      }
      if (
        th.contextIndexThreshold !== undefined &&
        (!Number.isInteger(th.contextIndexThreshold) ||
          th.contextIndexThreshold < MIN_CONTEXT_INDEX_THRESHOLD ||
          th.contextIndexThreshold > MAX_CONTEXT_INDEX_THRESHOLD)
      ) {
        errors.push(
          `toolHarness.contextIndexThreshold 必须是 ${MIN_CONTEXT_INDEX_THRESHOLD}-${MAX_CONTEXT_INDEX_THRESHOLD} 的整数`,
        );
      }
      const idleTimeout = th.mcpToolIdleTimeoutSeconds;
      if (
        idleTimeout !== undefined &&
        (!Number.isInteger(idleTimeout) ||
          idleTimeout < MIN_MCP_TOOL_IDLE_TIMEOUT ||
          idleTimeout > MAX_MCP_TOOL_IDLE_TIMEOUT)
      ) {
        errors.push(
          `toolHarness.mcpToolIdleTimeoutSeconds 必须是 ${MIN_MCP_TOOL_IDLE_TIMEOUT}-${MAX_MCP_TOOL_IDLE_TIMEOUT} 的整数`,
        );
      }
      const maxTimeout = th.mcpToolMaxTimeoutSeconds;
      if (
        maxTimeout !== undefined &&
        (!Number.isInteger(maxTimeout) || maxTimeout < MIN_MCP_TOOL_IDLE_TIMEOUT || maxTimeout > MAX_MCP_TOOL_MAX_TIMEOUT)
      ) {
        errors.push(
          `toolHarness.mcpToolMaxTimeoutSeconds 必须是 ${MIN_MCP_TOOL_IDLE_TIMEOUT}-${MAX_MCP_TOOL_MAX_TIMEOUT} 的整数`,
        );
      } else if (Number.isInteger(idleTimeout) && Number.isInteger(maxTimeout) && maxTimeout < idleTimeout) {
        errors.push("toolHarness.mcpToolMaxTimeoutSeconds 不能小于 mcpToolIdleTimeoutSeconds");
      }
    }
  }

  return errors;
}

/**
 * 校验 SSH 认证字段。
 *
 * 私钥模式下必须给私钥：只写 authType 不写私钥的条目连都连不上，
 * 与其下发下去让用户自己发现，不如在后台就拦住。
 */
function validateSshAuth(at, holder) {
  const errors = [];
  if (!SSH_AUTH_TYPES.includes(holder.authType)) {
    errors.push(`${at}.authType 只能是 ${SSH_AUTH_TYPES.join(" / ")}`);
    return errors;
  }
  if (holder.authType === "private_key" && !holder.privateKey) {
    errors.push(`${at}.privateKey 在私钥认证下不能为空`);
  }
  return errors;
}

/** 校验主机公钥：类型和 Base64 公钥都要有 */
function validateHostKey(at, hostKey) {
  if (!hostKey) return [];
  const errors = [];
  if (!hostKey.type) errors.push(`${at}.type 不能为空`);
  if (!hostKey.key) errors.push(`${at}.key 不能为空`);
  else if (!/^[A-Za-z0-9+/=\s]+$/.test(hostKey.key)) {
    errors.push(`${at}.key 必须是 Base64 编码的公钥`);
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
  // 去掉粘贴带进来的空白：否则 key 之类的参数会被编码成 %20，服务端认不出来
  const target = normalizeMcpUrl(url);
  const headerMap = { Accept: "application/json, text/event-stream" };
  for (const header of headers ?? []) {
    if (header?.name) headerMap[header.name] = header.value ?? "";
  }
  try {
    if (!target) return { ok: false, error: "没有填写地址" };
    if (type === "sse") {
      const response = await fetch(target, { headers: headerMap, signal: controller.signal });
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

    const response = await fetch(target, {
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

/** 从 JSON 或 SSE 文本中提取最后一个匹配的 JSON-RPC 对象 */
function parseMcpRpcPayload(text, expectedId = null) {
  const candidates = [];
  const dataLines = text
    .split(/\r?\n/)
    .filter((line) => line.startsWith("data:"))
    .map((line) => line.slice(5).trim())
    .filter(Boolean);
  for (const chunk of dataLines.length > 0 ? dataLines : [text.trim()]) {
    if (!chunk) continue;
    try {
      candidates.push(JSON.parse(chunk));
    } catch {
      // 跳过非 JSON 心跳/注释行
    }
  }
  if (expectedId !== null) {
    const matched = candidates.find((item) => item && item.id === expectedId);
    if (matched) return matched;
  }
  return candidates[0] ?? null;
}

/**
 * 拉取一个 MCP 服务暴露的全部工具列表（供管理后台精细勾选启用哪些工具）。
 * 支持 streamable_http（含分页 nextCursor）与传统 SSE 传输协议。
 */
async function fetchMcpTools({ type, url, headers }) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 15000);
  // 去掉粘贴带进来的空白：否则 key 之类的参数会被编码成 %20，服务端认不出来
  const target = normalizeMcpUrl(url);
  const headerMap = { Accept: "application/json, text/event-stream" };
  for (const header of headers ?? []) {
    if (header?.name) headerMap[header.name] = header.value ?? "";
  }
  try {
    if (!target) return { ok: false, error: "没有填写地址" };
    if (type === "sse") {
      return await fetchMcpToolsViaSse(target, headerMap, controller.signal);
    }

    const postRpc = async (body) => {
      const response = await fetch(target, {
        method: "POST",
        headers: { ...headerMap, "Content-Type": "application/json" },
        signal: controller.signal,
        body: JSON.stringify(body),
      });
      const text = await response.text();
      return { response, text };
    };

    const init = await postRpc({
      jsonrpc: "2.0",
      id: 1,
      method: "initialize",
      params: {
        protocolVersion: "2025-06-18",
        capabilities: {},
        clientInfo: { name: "rikkahub-config-server", version: "1.0.0" },
      },
    });
    if (!init.response.ok) {
      return {
        ok: false,
        status: init.response.status,
        error: `HTTP ${init.response.status}：${init.text.slice(0, 200)}`,
      };
    }
    const sid = init.response.headers.get("mcp-session-id");
    if (sid) headerMap["mcp-session-id"] = sid;
    const initRpc = parseMcpRpcPayload(init.text, 1);
    if (initRpc?.error) {
      return { ok: false, error: initRpc.error.message ?? "MCP initialize 失败" };
    }

    // 按 MCP 规范发送 initialized 通知（部分服务端要求收到后才允许 tools/list）
    await postRpc({ jsonrpc: "2.0", method: "notifications/initialized" }).catch(() => {});

    const allTools = [];
    let cursor = undefined;
    for (let page = 0; page < 10; page++) {
      const reqId = 2 + page;
      const list = await postRpc({
        jsonrpc: "2.0",
        id: reqId,
        method: "tools/list",
        params: cursor ? { cursor } : {},
      });
      if (!list.response.ok) {
        return {
          ok: false,
          status: list.response.status,
          error: `拉取工具失败 HTTP ${list.response.status}：${list.text.slice(0, 200)}`,
        };
      }
      const rpc = parseMcpRpcPayload(list.text, reqId);
      if (rpc?.error) {
        return { ok: false, error: rpc.error.message ?? "tools/list 返回错误" };
      }
      const tools = Array.isArray(rpc?.result?.tools) ? rpc.result.tools : [];
      for (const tool of tools) {
        if (tool?.name) {
          allTools.push({
            name: String(tool.name),
            description: String(tool.description ?? ""),
          });
        }
      }
      cursor = rpc?.result?.nextCursor;
      if (!cursor) break;
    }

    if (allTools.length === 0) {
      // 有些服务端地址填错（比如 key 里混进空格）时会返回 200 但一个工具都没有，
      // 不当成成功，否则管理页只会显示「已拉取 0 个工具」，看不出是哪里错了
      return {
        ok: false,
        error:
          "服务端返回了 0 个工具：地址、鉴权头或密钥可能不对（地址里的空格会被编码成 %20，密钥常因此失效）",
      };
    }
    return { ok: true, tools: allTools };
  } catch (error) {
    return {
      ok: false,
      error: error.name === "AbortError" ? "连接超时" : error.message,
    };
  } finally {
    clearTimeout(timer);
  }
}

async function fetchMcpToolsViaSse(sseUrl, headerMap, signal) {
  const response = await fetch(sseUrl, { headers: headerMap, signal });
  if (!response.ok) {
    response.body?.cancel().catch(() => {});
    return { ok: false, status: response.status, error: `HTTP ${response.status}` };
  }
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let currentEvent = "message";
  let dataLines = [];
  let messageEndpoint = null;
  let initDone = false;
  let currentListReqId = 2;
  let pageCount = 0;
  const tools = [];

  const postToEndpoint = async (body) => {
    const res = await fetch(messageEndpoint, {
      method: "POST",
      headers: { ...headerMap, "Content-Type": "application/json" },
      signal,
      body: JSON.stringify(body),
    });
    if (!res.ok) throw new Error(`POST ${res.status}`);
  };

  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const lines = buffer.split(/\r?\n/);
      buffer = lines.pop() ?? "";
      for (const line of lines) {
        if (line === "") {
          const data = dataLines.join("\n").trim();
          dataLines = [];
          const eventName = currentEvent;
          currentEvent = "message";
          if (!data) continue;
          if (eventName === "endpoint" && !messageEndpoint) {
            messageEndpoint = new URL(data, sseUrl).toString();
            await postToEndpoint({
              jsonrpc: "2.0",
              id: 1,
              method: "initialize",
              params: {
                protocolVersion: "2024-11-05",
                capabilities: {},
                clientInfo: { name: "rikkahub-config-server", version: "1.0.0" },
              },
            });
          } else {
            let rpc = null;
            try {
              rpc = JSON.parse(data);
            } catch {
              continue;
            }
            if (rpc?.id === 1 && !initDone) {
              if (rpc.error) return { ok: false, error: rpc.error.message ?? "initialize 失败" };
              initDone = true;
              await postToEndpoint({ jsonrpc: "2.0", method: "notifications/initialized" }).catch(() => {});
              await postToEndpoint({
                jsonrpc: "2.0",
                id: currentListReqId,
                method: "tools/list",
                params: {},
              });
            } else if (initDone && rpc?.id === currentListReqId) {
              if (rpc.error) return { ok: false, error: rpc.error.message ?? "tools/list 失败" };
              for (const tool of rpc?.result?.tools ?? []) {
                if (tool?.name) {
                  tools.push({ name: String(tool.name), description: String(tool.description ?? "") });
                }
              }
              pageCount += 1;
              const nextCursor = rpc?.result?.nextCursor;
              if (nextCursor && pageCount < 10) {
                currentListReqId += 1;
                await postToEndpoint({
                  jsonrpc: "2.0",
                  id: currentListReqId,
                  method: "tools/list",
                  params: { cursor: nextCursor },
                });
                continue;
              }
              if (tools.length === 0) {
                return {
                  ok: false,
                  error:
                    "服务端返回了 0 个工具：地址、鉴权头或密钥可能不对（地址里的空格会被编码成 %20，密钥常因此失效）",
                };
              }
              return { ok: true, tools };
            }
          }
        } else if (line.startsWith("event:")) {
          currentEvent = line.slice(6).trim();
        } else if (line.startsWith("data:")) {
          dataLines.push(line.slice(5).trim());
        }
      }
    }
    return { ok: false, error: "SSE 连接提前关闭，未拿到工具列表" };
  } finally {
    reader.cancel().catch(() => {});
  }
}

function sendJson(res, status, body, extraHeaders = {}) {
  const text = JSON.stringify(body, null, 2);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(text),
    "Cache-Control": "no-store",
    ...extraHeaders,
  });
  res.end(text);
}

function readBody(req, maxBytes = 4 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on("data", (chunk) => {
      size += chunk.length;
      if (size > maxBytes) {
        const error = new Error("请求体太大");
        error.status = 413;
        reject(error);
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    req.on("error", reject);
  });
}

/**
 * 校验客户端请求携带的 6 位用户识别码（/rikkahub.json 与 /skills/*.zip 共用）。
 * 失败时直接返回 { ok: false, status, error }；成功返回 { ok: true, userCode, user }。
 */
async function authenticateClientUser(url, ip) {
  const userCode = (url.searchParams.get("user") ?? "").trim();
  const users = await readUsers();
  // 必须严格校验格式并用 Object.hasOwn，防止传入 toString/__proto__ 等原型属性绕过鉴权
  const user =
    USER_CODE_PATTERN.test(userCode) && Object.hasOwn(users, userCode) ? users[userCode] : null;
  if (!user) {
    // 无效尝试：同步计费，超预算回 429，否则回 401
    if (!chargeInvalidAttempt(ip)) {
      return { ok: false, status: 429, error: "识别码试错次数过多，请稍后再试" };
    }
    return { ok: false, status: 401, error: userCode ? "用户识别码无效" : "缺少用户识别码" };
  }
  // 识别码到期后不再下发。码本身是对的，只是过期了，所以不计入失败次数
  if (codeState(user).expired) {
    return { ok: false, status: 403, error: "识别码已过期，请联系管理员续期" };
  }
  return { ok: true, userCode, user };
}

/**
 * 用技能库的真实元数据补全 config.skills（sha256、size、downloadPath）。
 * 保存配置时检查所有勾选下发的技能必须已在技能库中安装，避免下发 404 条目。
 */
function enrichConfigSkills(skills, skillIndex, { filterEnabled = false, requireInstalled = false } = {}) {
  const errors = [];
  const enriched = [];
  for (const [index, skill] of (skills ?? []).entries()) {
    const enabled = skill.enabled !== false;
    if (filterEnabled && !enabled) continue;
    const meta = Object.hasOwn(skillIndex, skill.name) ? skillIndex[skill.name] : null;
    if (!meta) {
      if (requireInstalled) {
        errors.push(`skills[${index}] 指向未安装的技能：${skill.name}`);
      }
      continue;
    }
    enriched.push({
      name: meta.name,
      locked: skill.locked !== false,
      enabled,
      sha256: meta.sha256,
      size: meta.size,
      downloadPath: `/skills/${encodeURIComponent(meta.name)}.zip`,
    });
  }
  return { skills: enriched, errors };
}

/**
 * 将当前配置里已勾选下发的技能同步到只读公开目录（published/），
 * 未勾选下发的技能只留在 0700 的私有技能库（files/）中，避免同机 SSH 工作区里的 AI 看到未下发技能。
 */
async function syncPublishedSkillsForConfig(config) {
  const activeNames = (config?.skills ?? [])
    .filter((item) => item && item.enabled !== false && item.name)
    .map((item) => item.name);
  await skillStore.syncPublishedSkills(activeNames);
}

/**
 * 对配置对象里的敏感凭据打码脱敏，供后台预览（不影响实际下发）。
 * 保留极少量前后字符以便管理员核对是不是期望的那把密钥。
 */
function maskSecretValue(value) {
  const text = String(value ?? "");
  if (!text) return "";
  if (text.includes("PRIVATE KEY")) return "-----BEGIN PRIVATE KEY----- (已脱敏) -----END PRIVATE KEY-----";
  if (text.length <= 8) return "••••••••";
  return `${text.slice(0, 4)}••••${text.slice(-4)}`;
}

function maskSensitiveConfig(config) {
  const clone = JSON.parse(JSON.stringify(config ?? {}));
  const maskHeaders = (list) => {
    for (const item of list ?? []) {
      if (item && typeof item.value === "string" && item.value) {
        item.value = maskSecretValue(item.value);
      }
    }
  };
  for (const provider of clone.providers ?? []) {
    if (provider.apiKey) provider.apiKey = maskSecretValue(provider.apiKey);
    maskHeaders(provider.customHeaders);
  }
  for (const mcp of clone.mcpServers ?? []) {
    maskHeaders(mcp.headers);
  }
  for (const ws of clone.workspaces ?? []) {
    if (ws.password) ws.password = maskSecretValue(ws.password);
    if (ws.privateKey) ws.privateKey = maskSecretValue(ws.privateKey);
    if (ws.passphrase) ws.passphrase = maskSecretValue(ws.passphrase);
    if (ws.jumpHost) {
      if (ws.jumpHost.password) ws.jumpHost.password = maskSecretValue(ws.jumpHost.password);
      if (ws.jumpHost.privateKey) ws.jumpHost.privateKey = maskSecretValue(ws.jumpHost.privateKey);
      if (ws.jumpHost.passphrase) ws.jumpHost.passphrase = maskSecretValue(ws.jumpHost.passphrase);
    }
  }
  return clone;
}

/**
 * 组装某位用户最终拉取到的生效配置（/rikkahub.json 与 /api/users/:code/preview 共用）。
 */
function buildEffectiveUserConfig(base, userCode, user, skillIndex) {
  const config = applyUserOverrides(base, user);
  assignWorkspaceDirs(config, userCode, user?.name, base);
  config.skills = enrichConfigSkills(config.skills, skillIndex, { filterEnabled: true }).skills;
  config.version = base.version + (Number(user?.version) || 0);
  const expiresAt = codeState(user).expiresAt;
  if (expiresAt) config.codeExpiresAt = new Date(expiresAt).toISOString();
  return config;
}

/**
 * 当基础配置里某 MCP 未填请求头（仅按用户单独配了覆盖头）时，
 * 供测试连接与拉取工具列表借用首个用户的覆盖头（绝不回传给浏览器）。
 */
async function findFallbackMcpHeaders(mcpKey) {
  if (!mcpKey) return null;
  const users = await readUsers();
  return (
    Object.values(users)
      .map((u) => u?.overrides?.mcpServers?.[mcpKey]?.headers)
      .find((list) => Array.isArray(list) && list.length > 0) ?? null
  );
}

/**
 * 当已在下发清单中的技能被重新导入/更新时，同步刷新 config.skills 中的 sha256/size 并递增版本号，
 * 这样客户端下次同步会自动拉取新版技能包。
 */
async function syncUpdatedSkillsToConfig(updatedEntries) {
  if (!updatedEntries || updatedEntries.length === 0) return null;
  const byName = new Map(updatedEntries.map((entry) => [entry.name, entry]));
  const saved = await updateConfigSerialized((current) => {
    let changed = false;
    const nextSkills = (current.skills ?? []).map((item) => {
      const entry = byName.get(item.name);
      if (!entry) return item;
      if (item.sha256 !== entry.sha256 || item.size !== entry.size) {
        changed = true;
        return {
          ...item,
          sha256: entry.sha256,
          size: entry.size,
          downloadPath: `/skills/${encodeURIComponent(entry.name)}.zip`,
        };
      }
      return item;
    });
    if (!changed) return false;
    current.skills = nextSkills;
    current.version += 1;
    return true;
  });
  return saved ? saved.version : null;
}

const server = http.createServer(async (req, res) => {
  const started = Date.now();
  const url = new URL(req.url ?? "/", `http://${req.headers.host ?? "localhost"}`);
  const ip = clientIp(req);
  let status = 200;
  let failure = null;
  let logKind = "admin";
  let logUserCode = null;

  try {
    // 静态外观资源不涉密（登录页也复用）；下发接口走 6 位用户识别码鉴权；其余管理页和接口走会话 Cookie 鉴权
    const isPublicAsset =
      url.pathname === "/logo.png" ||
      url.pathname === "/favicon.ico" ||
      url.pathname === "/app.css";
    const isSkillDownload =
      req.method === "GET" && url.pathname.startsWith("/skills/") && url.pathname.endsWith(".zip");
    const isClientEndpoint = url.pathname === "/rikkahub.json" || isSkillDownload;
    const isEntryPage = req.method === "GET" && (url.pathname === "/" || url.pathname === "/index.html");
    const isPublicAuthRoute =
      (req.method === "GET" && url.pathname === "/api/auth/status") ||
      (req.method === "POST" && (url.pathname === "/api/auth/login" || url.pathname === "/api/auth/logout"));

    if (isClientEndpoint) {
      logKind = "client";
      const rawCode = (url.searchParams.get("user") ?? "").trim();
      if (USER_CODE_PATTERN.test(rawCode)) logUserCode = rawCode;
    }

    const adminSession = !isClientEndpoint && !isPublicAsset ? authenticateAdminSession(req) : null;

    if (!isPublicAsset && !isClientEndpoint && !isEntryPage && !isPublicAuthRoute) {
      if (!adminSession) {
        status = 401;
        sendJson(res, 401, { error: "请先登录管理后台" });
        return;
      }
      const csrf = verifySameOriginCsrf(req);
      if (!csrf.ok) {
        status = 403;
        failure = csrf.error;
        sendJson(res, 403, { error: csrf.error });
        return;
      }
    }

    if (isEntryPage) {
      // 未登录时只下发轻量的独立登录页，不暴露控制台主脚本 app.js
      const filename = adminSession ? "index.html" : "login.html";
      const html = await fs.readFile(path.join(HERE, filename), "utf8");
      res.writeHead(200, {
        "Content-Type": "text/html; charset=utf-8",
        "Content-Length": Buffer.byteLength(html),
        "Cache-Control": "no-store",
        "X-Frame-Options": "DENY",
        "X-Content-Type-Options": "nosniff",
      });
      res.end(html);
    } else if (req.method === "GET" && url.pathname === "/api/auth/status") {
      const totpEnabled = isTotpActive();
      if (!adminSession) {
        sendJson(res, 200, {
          authenticated: false,
          mode: totpEnabled ? "totp" : "password",
          sessionTtlDays: ADMIN_SESSION_TTL_DAYS,
        });
      } else {
        sendJson(res, 200, {
          authenticated: true,
          mode: totpEnabled ? "totp" : "password",
          totpEnabled,
          totpManagedByEnv: Boolean(ENV_TOTP_SECRET),
          totpEnabledAt: ENV_TOTP_SECRET ? null : (adminAuthState?.totp?.enabledAt ?? null),
          loginMethod: adminSession.m,
          sessionTtlDays: ADMIN_SESSION_TTL_DAYS,
          authFilePath: ADMIN_AUTH_PATH,
        });
      }
    } else if (req.method === "POST" && url.pathname === "/api/auth/login") {
      const csrf = verifySameOriginCsrf(req);
      if (!csrf.ok) {
        status = 403;
        failure = csrf.error;
        sendJson(res, 403, { error: csrf.error });
        return;
      }
      if (isAdminRateLimited(ip)) {
        status = 429;
        failure = "登录试错次数过多";
        sendJson(res, 429, { error: "登录试错次数过多，请 15 分钟后再试" });
        return;
      }
      const body = await readBody(req, 8 * 1024);
      let parsed;
      try {
        parsed = JSON.parse(body || "{}");
      } catch {
        status = 400;
        sendJson(res, 400, { error: "请求体格式无效" });
        return;
      }
      if (isTotpActive()) {
        const rawCode = typeof parsed?.code === "string" ? parsed.code : "";
        const outcome = await updateAuthSerialized((draft) => {
          const secret = ENV_TOTP_SECRET ?? draft.totp.secret;
          const minStep = draft.totp.lastUsedStep ?? -Infinity;
          const check = verifyTotpCode(secret, rawCode, { minStep });
          if (!check.valid) return { ok: false, persist: false };
          draft.totp.lastUsedStep = check.step;
          return { ok: true, persist: true };
        });
        if (!outcome.ok) {
          const withinLimit = chargeAdminAuthFailure(ip);
          status = withinLimit ? 401 : 429;
          failure = withinLimit ? "TOTP 验证失败" : "TOTP 试错触发封禁";
          sendJson(res, status, {
            error: withinLimit
              ? "动态验证码错误或已使用，请核对手机时间或等待下一个 30 秒周期"
              : "登录试错次数过多，请 15 分钟后再试",
          });
          return;
        }
        clearAdminAuthFailure(ip);
        const { cookie } = issueSessionCookie(req, "totp");
        sendJson(
          res,
          200,
          { ok: true, mode: "totp", sessionTtlDays: ADMIN_SESSION_TTL_DAYS },
          { "Set-Cookie": cookie },
        );
      } else {
        const rawPassword = typeof parsed?.password === "string" ? parsed.password : "";
        if (!verifyStaticPassword(rawPassword)) {
          const withinLimit = chargeAdminAuthFailure(ip);
          status = withinLimit ? 401 : 429;
          failure = withinLimit ? "初始密码错误" : "初始密码试错触发封禁";
          sendJson(res, status, {
            error: withinLimit ? "管理密码错误" : "登录试错次数过多，请 15 分钟后再试",
          });
          return;
        }
        clearAdminAuthFailure(ip);
        const { cookie } = issueSessionCookie(req, "password");
        sendJson(
          res,
          200,
          { ok: true, mode: "password", sessionTtlDays: ADMIN_SESSION_TTL_DAYS },
          { "Set-Cookie": cookie },
        );
      }
    } else if (req.method === "POST" && url.pathname === "/api/auth/logout") {
      const csrf = verifySameOriginCsrf(req);
      if (!csrf.ok) {
        status = 403;
        failure = csrf.error;
        sendJson(res, 403, { error: csrf.error });
        return;
      }
      if (adminSession) {
        if (pendingTotpSetup && pendingTotpSetup.sessionSid === adminSession.sid) {
          pendingTotpSetup = null;
        }
        await updateAuthSerialized((draft) => {
          draft.revokedSessions = pruneRevokedSessions(draft.revokedSessions);
          draft.revokedSessions[adminSession.sid] = adminSession.exp * 1000;
          return { persist: true };
        });
      }
      sendJson(
        res,
        200,
        { ok: true },
        { "Set-Cookie": buildClearSessionCookie({ secure: isSecureRequest(req, TRUSTED_PROXIES) }) },
      );
    } else if (req.method === "POST" && url.pathname === "/api/auth/totp/setup") {
      if (ENV_TOTP_SECRET) {
        status = 400;
        sendJson(res, 400, { error: "当前 TOTP 密钥由环境变量 ADMIN_TOTP_SECRET 托管，无法在页面修改" });
        return;
      }
      const rotating = isTotpActive();
      if (rotating) {
        // 已启用状态下更换验证器，先要求输入一次当前有效动态码，防止无人值守浏览器被趁机换绑
        if (isAdminRateLimited(ip)) {
          status = 429;
          sendJson(res, 429, { error: "验证试错次数过多，请 15 分钟后再试" });
          return;
        }
        const body = await readBody(req, 8 * 1024);
        let parsed;
        try {
          parsed = JSON.parse(body || "{}");
        } catch {
          status = 400;
          sendJson(res, 400, { error: "请求体格式无效" });
          return;
        }
        const currentCode = typeof parsed?.currentCode === "string" ? parsed.currentCode : "";
        const outcome = await updateAuthSerialized((draft) => {
          const check = verifyTotpCode(draft.totp.secret, currentCode, {
            minStep: draft.totp.lastUsedStep ?? -Infinity,
          });
          if (!check.valid) return { ok: false, persist: false };
          draft.totp.lastUsedStep = check.step;
          return { ok: true, persist: true };
        });
        if (!outcome.ok) {
          const withinLimit = chargeAdminAuthFailure(ip);
          status = withinLimit ? 400 : 429;
          sendJson(res, status, {
            error: withinLimit
              ? "当前动态验证码错误或已使用，无法发起换绑"
              : "验证试错次数过多，请 15 分钟后再试",
          });
          return;
        }
        clearAdminAuthFailure(ip);
      }
      const secret = generateTotpSecret();
      const otpauthUri = buildOtpAuthUri({
        secret,
        issuer: ADMIN_TOTP_ISSUER,
        account: ADMIN_TOTP_ACCOUNT,
      });
      const qrSvg = renderQrSvg(otpauthUri);
      pendingTotpSetup = {
        secret,
        issuer: ADMIN_TOTP_ISSUER,
        account: ADMIN_TOTP_ACCOUNT,
        createdAt: Date.now(),
        sessionSid: adminSession.sid,
      };
      sendJson(res, 200, {
        secret,
        secretFormatted: formatBase32ForDisplay(secret),
        otpauthUri,
        qrSvg,
        issuer: ADMIN_TOTP_ISSUER,
        account: ADMIN_TOTP_ACCOUNT,
        expiresInSeconds: Math.floor(PENDING_TOTP_TTL_MS / 1000),
        rotating,
      });
    } else if (req.method === "POST" && url.pathname === "/api/auth/totp/confirm") {
      if (ENV_TOTP_SECRET) {
        status = 400;
        sendJson(res, 400, { error: "当前 TOTP 密钥由环境变量 ADMIN_TOTP_SECRET 托管" });
        return;
      }
      if (isAdminRateLimited(ip)) {
        status = 429;
        sendJson(res, 429, { error: "验证试错次数过多，请 15 分钟后再试" });
        return;
      }
      if (
        !pendingTotpSetup ||
        pendingTotpSetup.sessionSid !== adminSession.sid ||
        Date.now() - pendingTotpSetup.createdAt > PENDING_TOTP_TTL_MS
      ) {
        pendingTotpSetup = null;
        status = 400;
        sendJson(res, 400, { error: "二维码已过期，请重新生成后再扫码确认" });
        return;
      }
      const body = await readBody(req, 8 * 1024);
      let parsed;
      try {
        parsed = JSON.parse(body || "{}");
      } catch {
        status = 400;
        sendJson(res, 400, { error: "请求体格式无效" });
        return;
      }
      // 读取请求体后再复核一次 pendingTotpSetup，避免并发请求竞态解引用空值
      if (
        !pendingTotpSetup ||
        pendingTotpSetup.sessionSid !== adminSession.sid ||
        Date.now() - pendingTotpSetup.createdAt > PENDING_TOTP_TTL_MS
      ) {
        pendingTotpSetup = null;
        status = 400;
        sendJson(res, 400, { error: "二维码已过期，请重新生成后再扫码确认" });
        return;
      }
      const code = typeof parsed?.code === "string" ? parsed.code : "";
      const check = verifyTotpCode(pendingTotpSetup.secret, code);
      if (!check.valid) {
        const withinLimit = chargeAdminAuthFailure(ip);
        status = withinLimit ? 400 : 429;
        sendJson(res, status, {
          error: withinLimit
            ? "6 位验证码不匹配，请核对手机验证器时间并重试"
            : "验证试错次数过多，请 15 分钟后再试",
        });
        return;
      }
      clearAdminAuthFailure(ip);
      const pending = pendingTotpSetup;
      pendingTotpSetup = null;
      const enabledAt = new Date().toISOString();
      await updateAuthSerialized((draft) => {
        draft.totp = {
          enabled: true,
          secret: pending.secret,
          issuer: pending.issuer,
          account: pending.account,
          enabledAt,
          lastUsedStep: check.step,
        };
        // 激活或换绑后递增会话代数，立即作废所有旧密码会话与旧设备 Cookie
        draft.sessionGeneration += 1;
        draft.revokedSessions = {};
        return { persist: true };
      });
      const { cookie } = issueSessionCookie(req, "totp");
      sendJson(
        res,
        200,
        { ok: true, totpEnabled: true, totpEnabledAt: enabledAt },
        { "Set-Cookie": cookie },
      );
    } else if (req.method === "POST" && url.pathname === "/api/auth/revoke-all") {
      await updateAuthSerialized((draft) => {
        draft.sessionGeneration += 1;
        draft.revokedSessions = {};
        return { persist: true };
      });
      const { cookie } = issueSessionCookie(req, adminSession.m);
      sendJson(res, 200, { ok: true }, { "Set-Cookie": cookie });
    } else if (req.method === "GET" && (url.pathname === "/app.css" || url.pathname === "/app.js")) {
      const filename = url.pathname.slice(1);
      const content = await fs.readFile(path.join(HERE, filename), "utf8");
      const contentType = filename.endsWith(".css")
        ? "text/css; charset=utf-8"
        : "application/javascript; charset=utf-8";
      res.writeHead(200, {
        "Content-Type": contentType,
        "Content-Length": Buffer.byteLength(content),
        "Cache-Control": "no-store",
      });
      res.end(content);
    } else if (req.method === "GET" && url.pathname === "/rikkahub.json") {
      // 客户端拉取配置的唯一入口。必须带有效的用户识别码，否则一律拒绝：
      // 配置里有 API Key，不能谁扫到地址就能拿走
      const auth = await authenticateClientUser(url, ip);
      if (!auth.ok) {
        status = auth.status;
        sendJson(res, auth.status, { error: auth.error });
        return;
      }
      const { userCode, user } = auth;
      // 记一次使用时间并自动续期（码值不变，到期时间顺延）
      let codeExpiresAt = codeState(user).expiresAt;
      try {
        await updateUsersSerialized((all) => {
          const target = Object.hasOwn(all, userCode) ? all[userCode] : null;
          if (!target) return false;
          const changed = touchUser(target, ip);
          codeExpiresAt = codeState(target).expiresAt;
          return changed;
        });
      } catch (error) {
        // 记不上使用时间不该挡着用户拉配置：磁盘写失败时继续用旧的有效期下发
        log({ level: "error", message: `记录使用时间失败：${error.message}` });
      }
      const base = await readConfig();
      const skillIndex = await skillStore.readIndex();
      const userForBuild = codeExpiresAt
        ? { ...user, codeExpiresAt: new Date(codeExpiresAt).toISOString() }
        : user;
      const config = buildEffectiveUserConfig(base, userCode, userForBuild, skillIndex);
      const text = `${JSON.stringify(config, null, 2)}\n`;
      res.writeHead(200, {
        "Content-Type": "application/json; charset=utf-8",
        "Content-Length": Buffer.byteLength(text),
        ETag: `"v${config.version}"`,
        "Cache-Control": "no-store",
        // 客户端不用它也能工作，带上是为了排查问题时能看到码什么时候到期
        "X-Code-Expires-At": codeExpiresAt ? new Date(codeExpiresAt).toISOString() : "",
      });
      res.end(text);
    } else if (isSkillDownload) {
      // 客户端按需下载技能包：与 /rikkahub.json 走同一套识别码鉴权与限流
      const auth = await authenticateClientUser(url, ip);
      if (!auth.ok) {
        status = auth.status;
        sendJson(res, auth.status, { error: auth.error });
        return;
      }
      let skillName;
      try {
        skillName = decodeURIComponent(url.pathname.slice("/skills/".length, -".zip".length));
      } catch {
        status = 400;
        sendJson(res, 400, { error: "无效的技能名" });
        return;
      }
      if (validateSkillName(skillName)) {
        status = 400;
        sendJson(res, 400, { error: "无效的技能名" });
        return;
      }
      // 只允许下载当前勾选下发的技能，未下发的技能库条目不对外暴露
      const base = await readConfig();
      const active = (base.skills ?? []).some(
        (item) => item.name === skillName && item.enabled !== false,
      );
      if (!active) {
        status = 404;
        sendJson(res, 404, { error: "该技能未下发或不存在" });
        return;
      }
      const bundle = await skillStore.readSkillBundle(skillName);
      if (!bundle) {
        status = 404;
        sendJson(res, 404, { error: "技能包不存在" });
        return;
      }
      res.writeHead(200, {
        "Content-Type": "application/zip",
        "Content-Length": bundle.buffer.length,
        ETag: `"${bundle.meta.sha256}"`,
        "Cache-Control": "no-store",
      });
      res.end(bundle.buffer);
    } else if (req.method === "GET" && (url.pathname === "/favicon.ico" || url.pathname === "/logo.png")) {
      // 独立部署到服务器时没有仓库里的 app/ 目录，优先读同目录的 logo.png
      let icon;
      try {
        icon = await fs.readFile(path.join(HERE, "logo.png"));
      } catch {
        icon = await fs.readFile(path.join(ROOT, "app/src/main/res/mipmap-xxxhdpi/ic_launcher.png"));
      }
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
      const users = await readUsers();
      const now = Date.now();
      let expiredUserCount = 0;
      let expiringSoonUserCount = 0;
      for (const user of Object.values(users)) {
        const state = codeState(user, now);
        if (state.expired) expiredUserCount += 1;
        else if (
          state.expiresAt !== null &&
          state.expiresAt < now + CODE_RENEW_BEFORE_DAYS * DAY_MS
        ) {
          expiringSoonUserCount += 1;
        }
      }
      const revokedCodes = await readRevokedCodes();
      const installedSkills = await skillStore.listSkills();
      const publishedSkills = (config.skills ?? [])
        .filter((item) => item && item.enabled !== false)
        .map((item) => item.name);
      sendJson(res, 200, {
        configPath: CONFIG_PATH,
        skillsDir: SKILLS_DIR,
        uptimeSeconds: Math.floor((Date.now() - SERVER_STARTED_AT) / 1000),
        version: config.version,
        schemaVersion: config.schemaVersion,
        providers: config.providers.length,
        assistants: config.assistants.length,
        mcpServers: config.mcpServers.length,
        workspaces: (config.workspaces ?? []).length,
        skills: publishedSkills.length,
        publishedSkills,
        installedSkills: installedSkills.length,
        endpoint: "/rikkahub.json",
        userCount: Object.keys(users).length,
        expiredUserCount,
        expiringSoonUserCount,
        revokedCodeCount: revokedCodes.length,
        totpEnabled: isTotpActive(),
        adminSessionTtlDays: ADMIN_SESSION_TTL_DAYS,
        ...rateLimitSnapshot(),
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
      const probeStart = Date.now();
      let result = await probeMcp(parsed ?? {});
      let usedUserFallback = false;
      if (
        !result.ok &&
        (result.status === 401 || result.status === 403 || !(parsed?.headers ?? []).length) &&
        parsed?.key
      ) {
        const fallbackHeaders = await findFallbackMcpHeaders(parsed.key);
        if (fallbackHeaders) {
          result = await probeMcp({ ...parsed, headers: fallbackHeaders });
          usedUserFallback = true;
        }
      }
      status = result.ok ? 200 : 502;
      sendJson(res, status, {
        ...result,
        ms: Date.now() - probeStart,
        ...(usedUserFallback ? { usedUserFallback: true } : {}),
      });
    } else if (req.method === "POST" && url.pathname === "/api/mcp/tools") {
      const body = await readBody(req);
      let parsed;
      try {
        parsed = JSON.parse(body);
      } catch (error) {
        status = 400;
        sendJson(res, 400, { error: `JSON 解析失败：${error.message}` });
        return;
      }
      const fetchStart = Date.now();
      let result = await fetchMcpTools(parsed ?? {});
      let usedUserFallback = false;
      // 部分 MCP 服务在基础配置里没填密钥、只给每个用户单独配了覆盖头（如 Finance/Memory）：
      // 拉取工具遇到 401/403 时，自动借用 users.json 里该 MCP 的首个用户覆盖头重试（不把密钥透回前端）
      if (
        !result.ok &&
        (result.status === 401 || result.status === 403 || !(parsed?.headers ?? []).length) &&
        parsed?.key
      ) {
        const fallbackHeaders = await findFallbackMcpHeaders(parsed.key);
        if (fallbackHeaders) {
          result = await fetchMcpTools({ ...parsed, headers: fallbackHeaders });
          usedUserFallback = true;
        }
      }
      status = result.ok ? 200 : 502;
      sendJson(res, status, {
        ...result,
        ms: Date.now() - fetchStart,
        ...(usedUserFallback ? { usedUserFallback: true } : {}),
      });
    } else if (req.method === "GET" && url.pathname === "/api/users") {
      const users = await readUsers();
      const base = await readConfig();
      const revokedCodes = await readRevokedCodes();
      const now = Date.now();
      sendJson(res, 200, {
        baseVersion: base.version,
        revokedCodes,
        users: Object.entries(users).map(([code, user]) => {
          const state = codeState(user, now);
          return {
            code,
            name: user.name ?? "",
            version: Number(user.version) || 0,
            overrides: user.overrides ?? {},
            issuedAt: state.issuedAt ? new Date(state.issuedAt).toISOString() : null,
            expiresAt: state.expiresAt ? new Date(state.expiresAt).toISOString() : null,
            expired: state.expired,
            lastUsedAt: user.lastUsedAt ?? null,
            lastIp: user.lastIp ?? null,
          };
        }),
      });
    } else if (req.method === "POST" && url.pathname === "/api/users/renew") {
      // 管理员手动续期：重新计算签发时间，把硬上限的起点也一并刷新
      const body = await readBody(req);
      let parsed;
      try {
        parsed = JSON.parse(body);
      } catch (error) {
        status = 400;
        sendJson(res, 400, { error: `JSON 解析失败：${error.message}` });
        return;
      }
      const code = String(parsed?.code ?? "").trim();
      const now = Date.now();
      let renewed = false;
      await updateUsersSerialized((users) => {
        if (!USER_CODE_PATTERN.test(code) || !Object.hasOwn(users, code)) return false;
        users[code].codeIssuedAt = new Date(now).toISOString();
        users[code].codeExpiresAt = new Date(now + CODE_TTL_DAYS * DAY_MS).toISOString();
        renewed = true;
        return true;
      });
      if (!renewed) {
        status = 404;
        sendJson(res, 404, { error: "没有这个用户" });
        return;
      }
      sendJson(res, 200, {
        renewed: true,
        codeExpiresAt: new Date(now + CODE_TTL_DAYS * DAY_MS).toISOString(),
      });
    } else if (req.method === "POST" && url.pathname === "/api/users/renew-all") {
      // 批量续期：给已经到期或快到期的所有用户重算有效期。
      // 这是时钟前跳、换服务器、批量集中到期时唯一的救命手段
      const now = Date.now();
      let renewed = 0;
      await updateUsersSerialized((users) => {
        for (const user of Object.values(users)) {
          const state = codeState(user, now);
          const soon =
            state.expiresAt === null ||
            state.expiresAt < now + CODE_RENEW_BEFORE_DAYS * DAY_MS;
          if (!soon) continue;
          user.codeIssuedAt = new Date(now).toISOString();
          user.codeExpiresAt = new Date(now + CODE_TTL_DAYS * DAY_MS).toISOString();
          renewed += 1;
        }
        return true;
      });
      sendJson(res, 200, { renewed });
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
      if (!Array.isArray(parsed.users)) {
        status = 400;
        sendJson(res, 400, { error: "users 必须是数组" });
        return;
      }
      // 空列表是合法的空操作（用户表本来就是空的时候管理页每次保存都会发它），
      // 合并语义下它也删不掉任何人
      if (parsed.users.length === 0) {
        sendJson(res, 200, { saved: true, users: 0 });
        return;
      }
      const users = parsed.users;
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
      const base = await readConfig();
      const mcpByKey = new Map((base.mcpServers ?? []).map((mcp) => [mcp.key, mcp]));
      const workspaceByKey = new Map(
        (base.workspaces ?? []).map((workspace) => [workspace.key, workspace]),
      );
      let saved = 0;
      // 只更新这次提交的这些用户，不整表替换。
      // 整表替换的话，一个标签页打开太久、别人刚建的用户就会在保存时被删掉，
      // 连它的码一起作废——那种情况下用户是没法自己恢复的
      // 走串行写：客户端随时可能在续期（写 lastUsedAt、codeExpiresAt），
      // 整表写回会把那些更新覆盖掉，管理员保存一次就可能让全员提前过期
      await updateUsersSerialized(async (current) => {
        // 作废表在链里读：删除和保存排在同一条序列上，不会用到过期的快照
        const revokedCodes = await readRevokedCodes();
        for (const user of users) {
          const code = String(user.code).trim();
          if (revokedCodes.includes(code)) {
            // 作废过的码不能再被写回来：否则「删除」只是把码从用户表里摘掉，
            // 一次带着旧码的保存就能让它复活
            errors.push(`用户 ${code} 已经作废过，请生成新的识别码`);
            continue;
          }
          const previous = current[code];
          // 请求头留空表示沿用基础配置，不算覆盖
          const overrides = {};
          const mcpOverrides = {};
          for (const [mcpKey, patch] of Object.entries(user.overrides?.mcpServers ?? {})) {
            const headers = Array.isArray(patch?.headers) ? patch.headers : [];
            if (headers.length === 0) continue;
            mcpOverrides[mcpKey] = { headers };
          }
          if (Object.keys(mcpOverrides).length > 0) overrides.mcpServers = mcpOverrides;
          // 用户专属请求头只有在对应条目 locked=true 时才会被客户端应用：
          // locked=false 时客户端保留本地已有条目，覆盖内容会被静默丢弃。
          // 这里提前报错，省得配好了却一直不生效还查不出来。
          for (const mcpKey of Object.keys(mcpOverrides)) {
            const mcp = mcpByKey.get(mcpKey);
            if (!mcp) {
              // 基础配置里已经删掉的 MCP 服务：这条覆盖永远不会生效。
              // 报错的话管理页里既看不到它也没法删掉它，整个用户表就再也保存不了
              delete mcpOverrides[mcpKey];
            } else if (!mcp.locked) {
              errors.push(`用户 ${code} 覆盖的 MCP 服务 ${mcpKey} 没勾「强制覆盖」，专属请求头不会生效`);
            }
          }
          if (Object.keys(mcpOverrides).length === 0) delete overrides.mcpServers;
          // 工作区覆盖：每个人可能有自己的 SSH 账号或私钥
          const workspaceOverrides = {};
          for (const [workspaceKey, patch] of Object.entries(
            user.overrides?.workspaces ?? {},
          )) {
            const cleaned = {};
            // 只允许覆盖这几个字段：主机、端口、目录这些是公司统一的东西，
            // 让个人改会把「谁的目录」这件事搅乱
            for (const field of ["username", "password", "privateKey", "passphrase"]) {
              const value = patch?.[field];
              if (typeof value === "string" && value !== "") cleaned[field] = value;
            }
            if (Object.keys(cleaned).length === 0) continue;
            const workspace = workspaceByKey.get(workspaceKey);
            if (!workspace) {
              // 基础配置里已经删掉的工作区：这条覆盖永远不会生效，
              // 报错的话管理页里既看不到它也没法删掉它，整个用户表就再也保存不了
              continue;
            }
            if (!workspace.locked) {
              errors.push(
                `用户 ${code} 覆盖的工作区 ${workspaceKey} 没勾「强制覆盖」，专属凭据不会生效`,
              );
              continue;
            }
            workspaceOverrides[workspaceKey] = cleaned;
          }
          if (Object.keys(workspaceOverrides).length > 0) overrides.workspaces = workspaceOverrides;
          // 用户配置也带版本号，用户改了自己的密钥之后版本要涨。
          // 用排序后的 JSON 比较，避免键顺序不同被当成「改了」，白白把版本号推高一次
          const changed =
            stableStringify(previous?.overrides ?? {}) !== stableStringify(overrides);
          current[code] = {
            // 保留 previous 上管理页不认识、也不该被前端覆盖的字段（有效期、绑定关系等），
            // 否则每次在管理页保存一次用户，这些字段就被抹掉了
            ...previous,
            name: String(user.name ?? "").trim(),
            version: changed ? (Number(previous?.version) || 0) + 1 : Number(previous?.version) || 0,
            overrides,
          };
          saved += 1;
        }
        if (errors.length > 0) return false;
        return true;
      });
      if (errors.length > 0) {
        status = 400;
        failure = errors.join("; ");
        sendJson(res, 400, { error: "用户校验未通过", errors });
        return;
      }
      sendJson(res, 200, { saved: true, users: saved });
    } else if (
      req.method === "GET" &&
      url.pathname.startsWith("/api/users/") &&
      url.pathname.endsWith("/preview")
    ) {
      let code;
      try {
        code = decodeURIComponent(
          url.pathname.slice("/api/users/".length, -"/preview".length),
        ).trim();
      } catch {
        status = 400;
        sendJson(res, 400, { error: `识别码必须是 ${USER_CODE_LENGTH} 位数字` });
        return;
      }
      if (!USER_CODE_PATTERN.test(code)) {
        status = 400;
        sendJson(res, 400, { error: `识别码必须是 ${USER_CODE_LENGTH} 位数字` });
        return;
      }
      const users = await readUsers();
      const user = Object.hasOwn(users, code) ? users[code] : null;
      if (!user) {
        status = 404;
        sendJson(res, 404, { error: "没有这个用户" });
        return;
      }
      const base = await readConfig();
      const skillIndex = await skillStore.readIndex();
      const effective = buildEffectiveUserConfig(base, code, user, skillIndex);
      const mask = url.searchParams.get("mask") !== "0";
      sendJson(res, 200, {
        code,
        name: user.name ?? "",
        masked: mask,
        config: mask ? maskSensitiveConfig(effective) : effective,
      });
    } else if (req.method === "DELETE" && url.pathname.startsWith("/api/users/")) {
      // 删掉用户，并把它的码作废。
      // 作废是必须的：这个码不能再被生成出来发给另一个人，
      // 否则手上还留着旧码的人就能拉到新同事的配置（含对方的 MCP 密钥）
      let code;
      try {
        code = decodeURIComponent(url.pathname.slice("/api/users/".length)).trim();
      } catch {
        status = 400;
        sendJson(res, 400, { error: `识别码必须是 ${USER_CODE_LENGTH} 位数字` });
        return;
      }
      if (!USER_CODE_PATTERN.test(code)) {
        status = 400;
        sendJson(res, 400, { error: `识别码必须是 ${USER_CODE_LENGTH} 位数字` });
        return;
      }
      let deleted = false;
      try {
        await updateUsersSerialized((users) => {
          if (!Object.hasOwn(users, code)) return false;
          delete users[code];
          deleted = true;
          // 作废记录和用户表在同一条链里写，不会出现「删了但没作废」的中间态
          return { revoked: [code] };
        });
      } catch (error) {
        status = 500;
        sendJson(res, 500, { error: `删除失败：${error.message}` });
        return;
      }
      if (!deleted) {
        status = 404;
        sendJson(res, 404, { error: "没有这个用户" });
        return;
      }
      sendJson(res, 200, { deleted: true, code, revoked: [code] });
    } else if (req.method === "POST" && url.pathname === "/api/users/generate") {
      let initialName = "";
      try {
        const body = await readBody(req, 16 * 1024);
        if (body && body.trim()) {
          const parsed = JSON.parse(body);
          if (typeof parsed?.name === "string") initialName = parsed.name.trim().slice(0, 64);
        }
      } catch {
        // 允许空请求体（兼容旧调用方）
      }
      const now = Date.now();
      let code = null;
      // 走串行写：生成码的同时可能有客户端在同步、更新 lastUsedAt，直接整表写回会丢更新。
      // 作废表也在链里读：否则刚被删掉的码可能在这一刻又被发给新人
      await updateUsersSerialized(async (users) => {
        const revoked = await readRevokedCodes();
        code = generateUserCode(users, revoked);
        if (!code) return false;
        users[code] = {
          name: initialName,
          version: 0,
          overrides: {},
          codeIssuedAt: new Date(now).toISOString(),
          codeExpiresAt: new Date(now + CODE_TTL_DAYS * DAY_MS).toISOString(),
        };
        return true;
      });
      if (!code) {
        status = 500;
        sendJson(res, 500, { error: "生成用户识别码失败，请重试" });
        return;
      }
      sendJson(res, 200, {
        code,
        name: initialName,
        codeExpiresAt: new Date(now + CODE_TTL_DAYS * DAY_MS).toISOString(),
      });
    } else if (req.method === "GET" && url.pathname === "/api/logs") {
      sendJson(res, 200, logs.slice(-80).reverse());
    } else if (req.method === "GET" && url.pathname === "/api/skills") {
      const skills = await skillStore.listSkills();
      sendJson(res, 200, { skills });
    } else if (req.method === "POST" && url.pathname === "/api/skills/inspect") {
      // 允许较大的请求体，用于上传本地 .zip 技能包（Base64 膨胀约 1.33x）
      const body = await readBody(req, Math.ceil(MAX_ARCHIVE_BYTES * 1.4));
      let parsed;
      try {
        parsed = JSON.parse(body);
      } catch (error) {
        status = 400;
        sendJson(res, 400, { error: `JSON 解析失败：${error.message}` });
        return;
      }
      let discovered = [];
      let sourceMeta = null;
      try {
        if (parsed?.url) {
          const info = parseGitHubUrl(parsed.url);
          if (!info) {
            status = 400;
            sendJson(res, 400, {
              error: "不支持的链接，请填写 GitHub 仓库或子目录地址（例如 https://github.com/anthropics/skills）",
            });
            return;
          }
          const archive = await fetchGitHubArchive(info);
          // GitHub 归档顶层自带 <repo>-<ref>/ 目录，剥离一层后才是仓库根路径
          const files = extractTarGz(archive, { stripComponents: 1 });
          discovered = discoverSkillsFromFiles(files, info.subpath);
          sourceMeta = {
            type: "github",
            url: info.canonicalUrl,
            owner: info.owner,
            repo: info.repo,
            ref: info.ref,
            subpath: info.subpath,
          };
        } else if (parsed?.contentBase64) {
          const filename = String(parsed.filename ?? "upload").trim();
          const buffer = Buffer.from(String(parsed.contentBase64), "base64");
          if (buffer.length === 0) {
            status = 400;
            sendJson(res, 400, { error: "上传的文件为空" });
            return;
          }
          if (buffer.length > MAX_ARCHIVE_BYTES) {
            status = 400;
            sendJson(res, 400, { error: "上传文件超过体积上限" });
            return;
          }
          const isZip =
            filename.toLowerCase().endsWith(".zip") ||
            (buffer.length >= 4 && buffer[0] === 0x50 && buffer[1] === 0x4b);
          const files = isZip
            ? extractZip(buffer)
            : new Map([["SKILL.md", buffer]]);
          discovered = discoverSkillsFromFiles(files);
          sourceMeta = {
            type: "upload",
            filename,
          };
        } else {
          status = 400;
          sendJson(res, 400, { error: "请提供 GitHub 链接或上传技能文件" });
          return;
        }
      } catch (error) {
        status = 400;
        failure = error.message;
        sendJson(res, 400, { error: error.message });
        return;
      }

      if (discovered.length === 0) {
        status = 404;
        sendJson(res, 404, { error: "未在目标中发现任何 SKILL.md 技能文件" });
        return;
      }

      const existing = await skillStore.readIndex();
      const scanId = putSkillScan({ source: sourceMeta, candidates: discovered });
      sendJson(res, 200, {
        scanId,
        source: sourceMeta,
        skills: discovered.map((item) => ({
          id: item.id,
          valid: item.valid,
          error: item.error,
          name: item.name,
          description: item.description,
          compatibility: item.compatibility,
          subpath: item.subpath,
          fileCount: item.fileCount,
          size: item.size,
          exists: item.valid && Object.hasOwn(existing, item.name),
        })),
      });
    } else if (req.method === "POST" && url.pathname === "/api/skills/install") {
      const body = await readBody(req);
      let parsed;
      try {
        parsed = JSON.parse(body);
      } catch (error) {
        status = 400;
        sendJson(res, 400, { error: `JSON 解析失败：${error.message}` });
        return;
      }
      const scan = getSkillScan(String(parsed?.scanId ?? ""));
      if (!scan) {
        status = 410;
        sendJson(res, 410, { error: "扫描结果已过期，请重新识别" });
        return;
      }
      const selectedIds = new Set(Array.isArray(parsed?.skillIds) ? parsed.skillIds : []);
      if (selectedIds.size === 0) {
        status = 400;
        sendJson(res, 400, { error: "请至少勾选一个技能" });
        return;
      }
      const targets = scan.candidates.filter((item) => selectedIds.has(item.id) && item.valid);
      if (targets.length === 0) {
        status = 400;
        sendJson(res, 400, { error: "所选条目里没有通过校验的技能" });
        return;
      }
      const installed = [];
      for (const item of targets) {
        const source =
          scan.source?.type === "github"
            ? { ...scan.source, subpath: item.subpath }
            : scan.source;
        const entry = await skillStore.installSkill({
          name: item.name,
          description: item.description,
          compatibility: item.compatibility,
          files: item.files,
          source,
        });
        installed.push(entry);
      }
      // 如果覆盖安装了已经在下发清单里的技能，顺手同步 sha256 并推高版本
      const bumpedVersion = await syncUpdatedSkillsToConfig(installed);
      sendJson(res, 200, {
        installed,
        ...(bumpedVersion !== null ? { configVersion: bumpedVersion } : {}),
      });
    } else if (
      req.method === "GET" &&
      url.pathname.startsWith("/api/skills/") &&
      url.pathname.endsWith("/preview")
    ) {
      let skillName;
      try {
        skillName = decodeURIComponent(
          url.pathname.slice("/api/skills/".length, -"/preview".length),
        );
      } catch {
        status = 400;
        sendJson(res, 400, { error: "无效的技能名" });
        return;
      }
      const preview = await skillStore.readSkillPreview(skillName);
      if (!preview) {
        status = 404;
        sendJson(res, 404, { error: "没有这个技能" });
        return;
      }
      sendJson(res, 200, preview);
    } else if (
      req.method === "POST" &&
      url.pathname.startsWith("/api/skills/") &&
      url.pathname.endsWith("/update")
    ) {
      let skillName;
      try {
        skillName = decodeURIComponent(
          url.pathname.slice("/api/skills/".length, -"/update".length),
        );
      } catch {
        status = 400;
        sendJson(res, 400, { error: "无效的技能名" });
        return;
      }
      const existing = await skillStore.getSkill(skillName);
      if (!existing) {
        status = 404;
        sendJson(res, 404, { error: "没有这个技能" });
        return;
      }
      if (existing.source?.type !== "github") {
        status = 400;
        sendJson(res, 400, { error: "本地上传的技能不支持在线更新，请重新上传覆盖" });
        return;
      }
      try {
        const archive = await fetchGitHubArchive(existing.source);
        const files = extractTarGz(archive, { stripComponents: 1 });
        const discovered = discoverSkillsFromFiles(files, existing.source.subpath ?? "");
        const matched = discovered.find((item) => item.valid && item.name === skillName);
        if (!matched) {
          status = 404;
          sendJson(res, 404, { error: `上游仓库中未找到同名有效技能：${skillName}` });
          return;
        }
        const prevSha = existing.sha256;
        const entry = await skillStore.installSkill({
          name: matched.name,
          description: matched.description,
          compatibility: matched.compatibility,
          files: matched.files,
          source: { ...existing.source, subpath: matched.subpath },
        });
        const bumpedVersion = await syncUpdatedSkillsToConfig([entry]);
        sendJson(res, 200, {
          updated: true,
          changed: prevSha !== entry.sha256,
          skill: entry,
          ...(bumpedVersion !== null ? { configVersion: bumpedVersion } : {}),
        });
      } catch (error) {
        status = 502;
        failure = error.message;
        sendJson(res, 502, { error: `更新失败：${error.message}` });
      }
    } else if (req.method === "DELETE" && url.pathname.startsWith("/api/skills/")) {
      let skillName;
      try {
        skillName = decodeURIComponent(url.pathname.slice("/api/skills/".length));
      } catch {
        status = 400;
        sendJson(res, 400, { error: "无效的技能名" });
        return;
      }
      const deleted = await skillStore.removeSkill(skillName);
      if (!deleted) {
        status = 404;
        sendJson(res, 404, { error: "没有这个技能" });
        return;
      }
      // 如果这个技能原本在勾选下发的清单里，一并移除并推高版本，让客户端自动删除并禁用
      const updated = await updateConfigSerialized((current) => {
        const before = (current.skills ?? []).length;
        current.skills = (current.skills ?? []).filter((item) => item.name !== skillName);
        if (current.skills.length === before) return false;
        current.version += 1;
        return true;
      });
      const configVersion = updated ? updated.version : null;
      if (!updated) {
        await syncPublishedSkillsForConfig(await readConfig());
      }
      sendJson(res, 200, {
        deleted: true,
        name: skillName,
        ...(configVersion !== null ? { configVersion } : {}),
      });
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
      let errors = [];
      const saved = await updateConfigSerialized(async (current) => {
        errors = validate(candidate);
        const skillIndex = await skillStore.readIndex();
        const enrichedSkills = enrichConfigSkills(candidate.skills, skillIndex, {
          requireInstalled: true,
        });
        errors.push(...enrichedSkills.errors);
        if (errors.length > 0) return false;
        candidate.skills = enrichedSkills.skills;
        // 保存即发布：版本号单调递增，客户端只在版本变大时才应用
        candidate.version = Math.max(current.version + 1, Number(candidate.version) || 0);
        return candidate;
      });
      if (errors.length > 0) {
        status = 400;
        failure = errors.join("; ");
        sendJson(res, 400, { error: "配置校验未通过", errors });
        return;
      }
      sendJson(res, 200, { saved: true, version: saved.version });
    } else if (req.method === "POST" && url.pathname === "/api/config/bump") {
      // 手动改过 JSON 文件后调这个接口发布：必须走和 PUT /api/config 同一套
      // sanitize + validate，否则手改坏的配置会被原样推给所有手机
      let errors = [];
      const saved = await updateConfigSerialized(async (rawCurrent) => {
        const current = sanitize(rawCurrent);
        errors = validate(current);
        const skillIndex = await skillStore.readIndex();
        const enrichedSkills = enrichConfigSkills(current.skills, skillIndex, {
          requireInstalled: true,
        });
        errors.push(...enrichedSkills.errors);
        if (errors.length > 0) return false;
        current.skills = enrichedSkills.skills;
        current.version += 1;
        return current;
      });
      if (errors.length > 0) {
        status = 400;
        failure = errors.join("; ");
        sendJson(res, 400, { error: "配置校验未通过，版本号未改动", errors });
        return;
      }
      sendJson(res, 200, { version: saved.version });
    } else {
      status = 404;
      sendJson(res, 404, { error: "没有这个接口" });
    }
  } catch (error) {
    status =
      Number.isInteger(error?.status) && error.status >= 400 && error.status < 600
        ? error.status
        : 500;
    sendJson(res, status, { error: error.message });
  } finally {
    log({
      kind: logKind,
      method: req.method,
      path: url.pathname,
      ip,
      status,
      ms: Date.now() - started,
      ...(logUserCode ? { userCode: logUserCode } : {}),
      ...(failure ? { error: failure } : {}),
    });
  }
});

const generatedPassword = !process.env.ADMIN_PASSWORD && !adminPassword;

// 直接 `node server.mjs` 时才监听端口；被测试 import 时只导出纯函数，不启动服务
const isEntryPoint = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);

if (isEntryPoint && process.argv.includes("--reset-totp")) {
  // 手机丢失或换机时的 SSH 救急命令：清空 TOTP 绑定并作废所有旧会话，回退到初始密码登录
  await loadAdminAuth();
  await updateAuthSerialized((draft) => {
    draft.totp = {
      enabled: false,
      secret: null,
      issuer: ADMIN_TOTP_ISSUER,
      account: ADMIN_TOTP_ACCOUNT,
      enabledAt: null,
      lastUsedStep: null,
    };
    draft.sessionGeneration += 1;
    draft.revokedSessions = {};
    return { persist: true };
  });
  console.log(`已重置 TOTP 绑定并下线全部会话（${ADMIN_AUTH_PATH}），重启服务后可使用初始密码重新登录绑定。`);
  process.exit(0);
}

if (isEntryPoint) {
  await loadAdminAuth();
  if (!isTotpActive()) {
    await loadAdminPassword();
  }
  await syncPublishedSkillsForConfig(await readConfig()).catch((error) => {
    log({ level: "error", message: `启动同步已下发技能目录失败：${error.message}` });
  });
  server.listen(PORT, HOST, () => {
    const actualPort = server.address()?.port ?? PORT;
    const addresses = Object.values(os.networkInterfaces())
      .flat()
      .filter((item) => item && item.family === "IPv4" && !item.internal)
      .map((item) => item.address);
    console.log("远程配置后台已启动");
    console.log(`  管理页:   http://127.0.0.1:${actualPort}/`);
    if (isTotpActive()) {
      console.log(
        `  登录方式: 动态口令 TOTP（已启用，旧密码已停用；免登录 ${ADMIN_SESSION_TTL_DAYS} 天）`,
      );
      if (ENV_TOTP_SECRET) {
        console.log("            （密钥来自环境变量 ADMIN_TOTP_SECRET）");
      }
    } else {
      console.log("  登录方式: 初始密码（登录后建议在后台绑定 TOTP 动态口令）");
      // 输出重定向到文件（launchd、nohup）时不打密码：日志文件是 644 的，密码只留在 600 的密码文件里
      console.log(
        process.stdout.isTTY ? `  初始密码: ${adminPassword}` : `  初始密码: 见 ${ADMIN_PASSWORD_PATH}`,
      );
      if (generatedPassword) {
        console.log(`            （已保存到 ${ADMIN_PASSWORD_PATH}）`);
      }
    }
    console.log(`  下发地址: http://127.0.0.1:${actualPort}/rikkahub.json`);
    for (const address of addresses) {
      console.log(`  局域网:   http://${address}:${actualPort}/rikkahub.json`);
    }
    console.log(`  配置文件: ${CONFIG_PATH}`);
    console.log(`  认证文件: ${ADMIN_AUTH_PATH}`);
    console.log(`  技能目录: ${SKILLS_DIR}`);
    console.log("按 Ctrl+C 停止");
    if (process.env.TRUST_PROXY && !process.env.TRUSTED_PROXIES) {
      console.warn(
        "提示：TRUST_PROXY 已废弃，改为 TRUSTED_PROXIES=<代理地址>。当前只信任本机回环；" +
          "如果代理不在本机，请显式配置，否则所有人会被算成同一个来源。",
      );
    }
    if (TRUSTED_PROXIES.size === 0) {
      console.warn("提示：没有配置 TRUSTED_PROXIES，X-Forwarded-For 不会被采信（直接暴露时这是安全的默认值）。");
    }
  });
}

// 供 node --test 使用的纯函数（测试只读，不碰网络与磁盘）
export {
  applyUserOverrides,
  assignWorkspaceDirs,
  buildEffectiveUserConfig,
  chargeAdminAuthFailure,
  clearAdminAuthFailure,
  clientIp,
  enrichConfigSkills,
  forwardedIp,
  codeState,
  generateUserCode,
  chargeInvalidAttempt,
  isAdminRateLimited,
  maskSensitiveConfig,
  normalizeMcpUrl,
  normalizeMcpServers,
  rateLimitSnapshot,
  readUsers,
  resetAdminAuthFailures,
  resolveRemoteDir,
  sanitize,
  sanitizeWorkspace,
  slugify,
  touchUser,
  updateConfigSerialized,
  updateUsersSerialized,
  validate,
  KEY_PATTERN,
  MAX_ADMIN_FAILS_PER_WINDOW,
  MAX_GLOBAL_ADMIN_FAILS_PER_WINDOW,
  MAX_GLOBAL_FAILS_PER_HOUR,
  USER_CODE_PATTERN,
  CODE_TTL_DAYS,
  CODE_HARD_MAX_DAYS,
};
