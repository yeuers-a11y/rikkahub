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

/** 管理页的登录密码，首次启动自动生成并写到 .local/config/admin-password.txt */
let adminPassword = process.env.ADMIN_PASSWORD ?? null;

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
/** 同一用户 lastUsedAt 的写盘间隔，避免每次拉取都落盘 */
const USAGE_WRITE_INTERVAL_MS = 60 * 60 * 1000;

/** 最近请求日志，给管理页看谁在下发 */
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
async function readConfig() {
  try {
    const text = await fs.readFile(CONFIG_PATH, "utf8");
    const parsed = JSON.parse(text);
    lastGoodConfig = { ...emptyConfig(), ...parsed };
    // 文件里的 workspaces 可能被手改成 null 或对象，这里统一成数组
    lastGoodConfig.workspaces = Array.isArray(lastGoodConfig.workspaces)
      ? lastGoodConfig.workspaces
      : [];
    return lastGoodConfig;
  } catch (error) {
    if (error.code === "ENOENT") return emptyConfig();
    log({ level: "error", message: `配置文件读取失败，已退回上一份可用配置：${error.message}` });
    // 深拷贝，避免调用方（bump 等）就地修改把兜底副本也改掉
    return lastGoodConfig ? JSON.parse(JSON.stringify(lastGoodConfig)) : emptyConfig();
  }
}

/** 最近一次成功读到的用户表，磁盘文件坏掉时用它兜底（否则所有人都拉不到配置） */
let lastGoodUsers = null;

async function readUsers() {
  try {
    const text = await fs.readFile(USERS_PATH, "utf8");
    const parsed = JSON.parse(text);
    lastGoodUsers = parsed && typeof parsed === "object" ? parsed : {};
    return lastGoodUsers;
  } catch (error) {
    if (error.code === "ENOENT") {
      // 文件整个不见了（比如被误删）：继续用上一份，别让所有人瞬间拿到 401
      // 还把失败次数打满，把自己锁在外面
      if (!lastGoodUsers) return {};
      log({ level: "error", message: "用户文件不存在，继续使用内存里的上一份" });
      return JSON.parse(JSON.stringify(lastGoodUsers));
    }
    log({ level: "error", message: `用户文件读取失败，已退回上一份可用数据：${error.message}` });
    return lastGoodUsers ? JSON.parse(JSON.stringify(lastGoodUsers)) : {};
  }
}

/**
 * 串行写用户表：先读磁盘、再改、再写，避免两个并发请求各自基于旧快照写回，把对方的更新覆盖掉。
 * 传进来的 mutator 就地修改用户对象，返回 false 表示没有变化、不需要落盘。
 */
let usersWriteChain = Promise.resolve();
function updateUsersSerialized(mutator) {
  const run = usersWriteChain.then(async () => {
    const users = await readUsers();
    // mutator 可以是异步的：作废表要在链里读，才能和删除操作排在同一条序列上
    const outcome = await mutator(users);
    if (outcome === false) return;
    // 作废记录和用户表在同一条链里写：两个并发删除不会互相覆盖作废记录
    if (outcome && Array.isArray(outcome.revoked) && outcome.revoked.length > 0) {
      const revoked = await readRevokedCodes();
      await writeRevokedCodes([...revoked, ...outcome.revoked]);
    }
    await writeUsers(users);
    lastGoodUsers = users;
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
    mcpServers: list(config.mcpServers).map((mcp) => ({
      ...pick(mcp, ["key", "locked", "type", "name", "enabled", "url"]),
      headers: headers(mcp.headers),
    })),
    workspaces,
    defaults: sanitizeDefaults(config.defaults),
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
      const userCode = (url.searchParams.get("user") ?? "").trim();
      const users = await readUsers();
      // 必须严格校验格式并用 Object.hasOwn，防止传入 toString/__proto__ 等原型属性绕过鉴权
      const user =
        USER_CODE_PATTERN.test(userCode) && Object.hasOwn(users, userCode) ? users[userCode] : null;
      if (!user) {
        // 无效尝试：同步计费，超预算回 429，否则回 401
        if (!chargeInvalidAttempt(ip)) {
          status = 429;
          sendJson(res, 429, { error: "识别码试错次数过多，请稍后再试" });
          return;
        }
        status = 401;
        sendJson(res, 401, {
          error: userCode ? "用户识别码无效" : "缺少用户识别码",
        });
        return;
      }
      // 成功不清零失败计数：否则只要持有一个有效码，
      // 交替使用「有效码 + 错误码」就能把失败计数无限清零，限流形同虚设
      // 有效码也不看限流状态：别人刷爆预算不该连累正常用户

      // 识别码到期后不再下发。码本身是对的，只是过期了，所以不计入失败次数
      if (codeState(user).expired) {
        status = 403;
        sendJson(res, 403, { error: "识别码已过期，请联系管理员续期" });
        return;
      }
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
      const config = applyUserOverrides(base, user);
      // 远程目录按用户分：同一个工作区，不同用户连过去看到的是各自的子目录
      assignWorkspaceDirs(config, userCode, user?.name, base);
      // 基础配置和用户覆盖各自递增版本号，累加后仍然单调递增
      config.version = base.version + (Number(user.version) || 0);
      // 顺带把有效期告诉客户端，App 里可以显示「还剩多少天」
      if (codeExpiresAt) config.codeExpiresAt = new Date(codeExpiresAt).toISOString();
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
      sendJson(res, 200, {
        configPath: CONFIG_PATH,
        version: config.version,
        schemaVersion: config.schemaVersion,
        providers: config.providers.length,
        assistants: config.assistants.length,
        mcpServers: config.mcpServers.length,
        workspaces: (config.workspaces ?? []).length,
        endpoint: "/rikkahub.json",
        userCount: Object.keys(users).length,
        expiredUserCount,
        expiringSoonUserCount,
        revokedCodeCount: revokedCodes.length,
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
      const result = await probeMcp(parsed ?? {});
      status = result.ok ? 200 : 502;
      sendJson(res, status, result);
    } else if (req.method === "GET" && url.pathname === "/api/users") {
      const users = await readUsers();
      const base = await readConfig();
      const revokedCodes = await readRevokedCodes();
      const now = Date.now();
      sendJson(res, 200, {
        baseVersion: base.version,
        revokedCodes,
        users: Object.entries(users).map(([code, user]) => {
          const state = codeState(user);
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
    } else if (req.method === "DELETE" && url.pathname.startsWith("/api/users/")) {
      // 删掉用户，并把它的码作废。
      // 作废是必须的：这个码不能再被生成出来发给另一个人，
      // 否则手上还留着旧码的人就能拉到新同事的配置（含对方的 MCP 密钥）
      const code = decodeURIComponent(url.pathname.slice("/api/users/".length)).trim();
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
      const now = Date.now();
      let code = null;
      // 走串行写：生成码的同时可能有客户端在同步、更新 lastUsedAt，直接整表写回会丢更新。
      // 作废表也在链里读：否则刚被删掉的码可能在这一刻又被发给新人
      await updateUsersSerialized(async (users) => {
        const revoked = await readRevokedCodes();
        code = generateUserCode(users, revoked);
        if (!code) return false;
        users[code] = {
          name: "",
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
        codeExpiresAt: new Date(now + CODE_TTL_DAYS * DAY_MS).toISOString(),
      });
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
      // 手动改过 JSON 文件后调这个接口发布：必须走和 PUT /api/config 同一套
      // sanitize + validate，否则手改坏的配置会被原样推给所有手机
      const current = sanitize(await readConfig());
      const errors = validate(current);
      if (errors.length > 0) {
        status = 400;
        failure = errors.join("; ");
        sendJson(res, 400, { error: "配置校验未通过，版本号未改动", errors });
        return;
      }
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

// 直接 `node server.mjs` 时才监听端口；被测试 import 时只导出纯函数，不启动服务
const isEntryPoint = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);

if (isEntryPoint) {
  await loadAdminPassword();
  server.listen(PORT, HOST, () => {
    const addresses = Object.values(os.networkInterfaces())
      .flat()
      .filter((item) => item && item.family === "IPv4" && !item.internal)
      .map((item) => item.address);
    console.log("远程配置后台已启动");
    console.log(`  管理页:   http://127.0.0.1:${PORT}/`);
    // 输出重定向到文件（launchd、nohup）时不打密码：日志文件是 644 的，密码只留在 600 的密码文件里
    console.log(
      process.stdout.isTTY ? `  登录密码: ${adminPassword}` : `  登录密码: 见 ${ADMIN_PASSWORD_PATH}`,
    );
    if (generatedPassword) {
      console.log(`            （已保存到 ${ADMIN_PASSWORD_PATH}）`);
    }
    console.log(`  下发地址: http://127.0.0.1:${PORT}/rikkahub.json`);
    for (const address of addresses) {
      console.log(`  局域网:   http://${address}:${PORT}/rikkahub.json`);
    }
    console.log(`  配置文件: ${CONFIG_PATH}`);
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
  clientIp,
  forwardedIp,
  codeState,
  generateUserCode,
  chargeInvalidAttempt,
  rateLimitSnapshot,
  resolveRemoteDir,
  sanitize,
  sanitizeWorkspace,
  slugify,
  touchUser,
  validate,
  KEY_PATTERN,
  MAX_GLOBAL_FAILS_PER_HOUR,
  USER_CODE_PATTERN,
  CODE_TTL_DAYS,
  CODE_HARD_MAX_DAYS,
};
