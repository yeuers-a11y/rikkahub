// 管理后台零依赖认证核心模块：
// - RFC 4648 Base32 编解码
// - RFC 6238 TOTP 动态口令生成与恒定时间校验（含单调时间步防重放）
// - ISO/IEC 18004 QR Code 纯本地矩阵编码与 SVG 渲染（用于后台扫码绑定，绝不把密钥发给任何第三方制码服务）
// - HMAC-SHA256 签名会话 Cookie 与同源 CSRF 校验

import crypto from "node:crypto";

export const TOTP_PERIOD_SECONDS = 30;
export const TOTP_DIGITS = 6;
export const TOTP_WINDOW = 1;
export const ADMIN_SESSION_COOKIE = "rikkahub_admin_session";
export const ADMIN_CSRF_HEADER = "x-rikkahub-admin";
export const DEFAULT_SESSION_TTL_DAYS = 30;

const BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
const BASE32_LOOKUP = new Map([...BASE32_ALPHABET].map((ch, idx) => [ch, idx]));

/**
 * 将二进制密钥编码为无填充大写 Base32（RFC 4648），供验证器 App 扫码或手动录入。
 */
export function encodeBase32(bytes) {
  const buf = Buffer.isBuffer(bytes) ? bytes : Buffer.from(bytes);
  let bits = 0;
  let value = 0;
  let output = "";
  for (const byte of buf) {
    value = (value << 8) | byte;
    bits += 8;
    while (bits >= 5) {
      output += BASE32_ALPHABET[(value >>> (bits - 5)) & 0x1f];
      bits -= 5;
    }
  }
  if (bits > 0) {
    output += BASE32_ALPHABET[(value << (5 - bits)) & 0x1f];
  }
  return output;
}

/**
 * 解码 Base32 密钥，容忍空格、连字符、大小写和末尾 `=` 填充，严格拒绝非法字符。
 */
export function decodeBase32(input) {
  const normalized = String(input ?? "")
    .toUpperCase()
    .replace(/[\s-]+/g, "")
    .replace(/=+$/, "");
  if (!normalized) {
    throw new Error("TOTP 密钥不能为空");
  }
  let bits = 0;
  let value = 0;
  const out = [];
  for (const ch of normalized) {
    const idx = BASE32_LOOKUP.get(ch);
    if (idx === undefined) {
      throw new Error(`TOTP 密钥包含非法 Base32 字符: ${ch}`);
    }
    value = (value << 5) | idx;
    bits += 5;
    if (bits >= 8) {
      out.push((value >>> (bits - 8)) & 0xff);
      bits -= 8;
    }
  }
  if (out.length === 0) {
    throw new Error("TOTP 密钥长度不足");
  }
  return Buffer.from(out);
}

/** 每 4 个字符分组，方便无法扫码时手动抄写进验证器 App */
export function formatBase32ForDisplay(secret) {
  const clean = String(secret ?? "")
    .toUpperCase()
    .replace(/[\s-]+/g, "");
  return clean.replace(/(.{4})(?=.)/g, "$1 ");
}

/** 生成 160 位（20 字节 → 32 位 Base32）随机 TOTP 密钥，符合 RFC 4226/6238 推荐熵值 */
export function generateTotpSecret(byteLength = 20) {
  return encodeBase32(crypto.randomBytes(byteLength));
}

export function totpStep(nowMs = Date.now(), period = TOTP_PERIOD_SECONDS) {
  return Math.floor(nowMs / 1000 / period);
}

/**
 * 生成指定时间步的 RFC 6238 TOTP 动态码（HMAC-SHA1，与所有主流验证器默认配置一致）。
 */
export function generateTotpCode(
  secretBase32,
  { step, nowMs = Date.now(), period = TOTP_PERIOD_SECONDS, digits = TOTP_DIGITS } = {},
) {
  const key = decodeBase32(secretBase32);
  const actualStep = step ?? totpStep(nowMs, period);
  if (!Number.isInteger(actualStep) || actualStep < 0) {
    throw new Error("无效的 TOTP 时间步");
  }
  const counter = Buffer.alloc(8);
  counter.writeBigUInt64BE(BigInt(actualStep));
  const hmac = crypto.createHmac("sha1", key).update(counter).digest();
  const offset = hmac[hmac.length - 1] & 0x0f;
  const binary =
    ((hmac[offset] & 0x7f) << 24) |
    ((hmac[offset + 1] & 0xff) << 16) |
    ((hmac[offset + 2] & 0xff) << 8) |
    (hmac[offset + 3] & 0xff);
  return String(binary % 10 ** digits).padStart(digits, "0");
}

/**
 * 校验用户输入的 6 位 TOTP 动态码。
 *
 * 安全要点：
 * - 允许 `±window`（默认 ±1 步，即 ±30 秒）容忍手机与服务器之间的轻微时钟偏差；
 * - 强制 `candidateStep > minStep`（`minStep` 为上次成功登录的时间步），
 *   防止同一枚动态码在 30 秒窗口内被重放或并发二次提交；
 * - 完整遍历窗口内所有候选时间步并使用 `timingSafeEqual`，避免时序侧信道泄露命中的偏移量。
 */
export function verifyTotpCode(
  secretBase32,
  rawCode,
  {
    nowMs = Date.now(),
    period = TOTP_PERIOD_SECONDS,
    digits = TOTP_DIGITS,
    window = TOTP_WINDOW,
    minStep = -Infinity,
  } = {},
) {
  const normalized = String(rawCode ?? "").replace(/[\s-]+/g, "");
  if (!new RegExp(`^\\d{${digits}}$`).test(normalized)) {
    return { valid: false, step: null };
  }
  let key;
  try {
    key = decodeBase32(secretBase32);
  } catch {
    return { valid: false, step: null };
  }
  const currentStep = totpStep(nowMs, period);
  const inputBuf = Buffer.from(normalized, "utf8");
  let matchedStep = null;

  for (let delta = -window; delta <= window; delta++) {
    const candidateStep = currentStep + delta;
    if (candidateStep < 0) continue;
    const counter = Buffer.alloc(8);
    counter.writeBigUInt64BE(BigInt(candidateStep));
    const hmac = crypto.createHmac("sha1", key).update(counter).digest();
    const offset = hmac[hmac.length - 1] & 0x0f;
    const binary =
      ((hmac[offset] & 0x7f) << 24) |
      ((hmac[offset + 1] & 0xff) << 16) |
      ((hmac[offset + 2] & 0xff) << 8) |
      (hmac[offset + 3] & 0xff);
    const expected = String(binary % 10 ** digits).padStart(digits, "0");
    const expectedBuf = Buffer.from(expected, "utf8");
    const equal =
      inputBuf.length === expectedBuf.length && crypto.timingSafeEqual(inputBuf, expectedBuf);
    if (equal && candidateStep > minStep && matchedStep === null) {
      matchedStep = candidateStep;
    }
  }

  return matchedStep !== null ? { valid: true, step: matchedStep } : { valid: false, step: null };
}

/**
 * 拼装标准 `otpauth://totp/...` URI，兼容 Apple 密码、1Password、Google Authenticator 等客户端。
 */
export function buildOtpAuthUri({
  secret,
  issuer = "RikkaHub",
  account = "admin",
  period = TOTP_PERIOD_SECONDS,
  digits = TOTP_DIGITS,
}) {
  const cleanSecret = String(secret ?? "")
    .toUpperCase()
    .replace(/[\s-]+/g, "");
  const label = `${encodeURIComponent(issuer)}:${encodeURIComponent(account)}`;
  const params = new URLSearchParams({
    secret: cleanSecret,
    issuer,
    algorithm: "SHA1",
    digits: String(digits),
    period: String(period),
  });
  return `otpauth://totp/${label}?${params.toString()}`;
}

/* ============================================================================
 * 会话 Cookie 签发、验签与同源 CSRF 防护
 * ============================================================================ */

export function parseCookies(cookieHeader) {
  const result = Object.create(null);
  const raw = String(cookieHeader ?? "");
  if (!raw) return result;
  for (const part of raw.split(";")) {
    const idx = part.indexOf("=");
    if (idx <= 0) continue;
    const key = part.slice(0, idx).trim();
    const val = part.slice(idx + 1).trim();
    if (!key) continue;
    try {
      result[key] = decodeURIComponent(val);
    } catch {
      result[key] = val;
    }
  }
  return result;
}

/**
 * 使用持久化的独立 sessionSecret 对会话载荷做 HMAC-SHA256 签名，
 * 服务重启后浏览器仍保持登录态，无需每次发版重新输动态码。
 */
export function signSessionToken({ sid, gen, method, iat, exp }, sessionSecret) {
  const payload = { v: 1, sid, gen, m: method, iat, exp };
  const payloadB64 = Buffer.from(JSON.stringify(payload), "utf8").toString("base64url");
  const sigB64 = crypto
    .createHmac("sha256", String(sessionSecret))
    .update(payloadB64)
    .digest("base64url");
  return `${payloadB64}.${sigB64}`;
}

export function verifySessionToken(
  token,
  sessionSecret,
  { expectedGen, revokedSessions = null, nowMs = Date.now() } = {},
) {
  if (typeof token !== "string" || !sessionSecret) return { valid: false, payload: null };
  const dot = token.indexOf(".");
  if (dot <= 0 || dot !== token.lastIndexOf(".")) return { valid: false, payload: null };
  const payloadB64 = token.slice(0, dot);
  const sigB64 = token.slice(dot + 1);
  if (!payloadB64 || !sigB64) return { valid: false, payload: null };

  const expectedSigB64 = crypto
    .createHmac("sha256", String(sessionSecret))
    .update(payloadB64)
    .digest("base64url");
  const givenBuf = Buffer.from(sigB64, "utf8");
  const expectedBuf = Buffer.from(expectedSigB64, "utf8");
  if (givenBuf.length !== expectedBuf.length || !crypto.timingSafeEqual(givenBuf, expectedBuf)) {
    return { valid: false, payload: null };
  }

  let payload;
  try {
    payload = JSON.parse(Buffer.from(payloadB64, "base64url").toString("utf8"));
  } catch {
    return { valid: false, payload: null };
  }
  if (
    !payload ||
    typeof payload !== "object" ||
    payload.v !== 1 ||
    typeof payload.sid !== "string" ||
    !payload.sid ||
    !Number.isInteger(payload.gen) ||
    !Number.isFinite(payload.exp) ||
    (payload.m !== "totp" && payload.m !== "password")
  ) {
    return { valid: false, payload: null };
  }
  if (expectedGen !== undefined && payload.gen !== expectedGen) {
    return { valid: false, payload: null };
  }
  if (payload.exp * 1000 <= nowMs) {
    return { valid: false, payload: null };
  }
  if (revokedSessions && Object.hasOwn(revokedSessions, payload.sid)) {
    return { valid: false, payload: null };
  }
  return { valid: true, payload };
}

export function buildSessionCookie(token, { maxAgeSeconds, secure = false } = {}) {
  const parts = [
    `${ADMIN_SESSION_COOKIE}=${encodeURIComponent(token)}`,
    "HttpOnly",
    "SameSite=Lax",
    "Path=/",
    `Max-Age=${Math.max(0, Math.floor(maxAgeSeconds ?? 0))}`,
  ];
  if (secure) parts.push("Secure");
  return parts.join("; ");
}

export function buildClearSessionCookie({ secure = false } = {}) {
  const parts = [
    `${ADMIN_SESSION_COOKIE}=`,
    "HttpOnly",
    "SameSite=Lax",
    "Path=/",
    "Max-Age=0",
  ];
  if (secure) parts.push("Secure");
  return parts.join("; ");
}

/**
 * 判断请求是否经由 HTTPS 到达，用于自动决定会话 Cookie 是否附加 `Secure` 标记：
 * 仅在来源对端位于 `trustedProxies` 白名单时才采信 `X-Forwarded-Proto`，避免伪造头干扰。
 */
export function isSecureRequest(req, trustedProxies = new Set()) {
  if (req?.socket?.encrypted) return true;
  const rawPeer = req?.socket?.remoteAddress ?? "";
  const peer = rawPeer.startsWith("::ffff:") ? rawPeer.slice(7) : rawPeer;
  if (!peer || !trustedProxies.has(peer)) return false;
  const protoHeader = String(req?.headers?.["x-forwarded-proto"] ?? "");
  const protos = protoHeader
    .split(",")
    .map((s) => s.trim().toLowerCase())
    .filter(Boolean);
  return protos.length > 0 && protos[protos.length - 1] === "https";
}

/**
 * 校验写操作（POST/PUT/DELETE/PATCH）的同源性与自定义请求头，防止 Cookie 自动携带引发 CSRF。
 */
export function verifySameOriginCsrf(req) {
  const method = String(req?.method ?? "GET").toUpperCase();
  if (method === "GET" || method === "HEAD" || method === "OPTIONS") {
    return { ok: true };
  }
  const headers = req?.headers ?? {};
  const secFetchSite = String(headers["sec-fetch-site"] ?? "").toLowerCase();
  if (secFetchSite && secFetchSite !== "same-origin" && secFetchSite !== "none") {
    return { ok: false, error: "拒绝跨站请求（Sec-Fetch-Site 校验失败）" };
  }
  const origin = headers.origin;
  if (origin) {
    let originHost = "";
    try {
      originHost = new URL(origin).host.toLowerCase();
    } catch {
      return { ok: false, error: "拒绝跨站请求（Origin 无效）" };
    }
    const expectedHost = String(headers.host ?? "").toLowerCase();
    if (!expectedHost || originHost !== expectedHost) {
      return { ok: false, error: "拒绝跨站请求（Origin 与当前站点不匹配）" };
    }
  }
  if (String(headers[ADMIN_CSRF_HEADER] ?? "") !== "1") {
    return { ok: false, error: "缺少管理接口校验头" };
  }
  return { ok: true };
}

/* ============================================================================
 * 纯本地 ISO/IEC 18004 QR Code 编码器（Version 1–10，Byte 模式，纠错等级 M）
 *
 * 覆盖最长 213 字节的 UTF-8 载荷（标准 otpauth:// URI 约 100–130 字节），
 * 不依赖任何第三方库，也不向外部 API 发送 TOTP 密钥。
 * ============================================================================ */

// ECC Level M（格式信息 EC 指示位 00），Version 1–10 规范参数表
const QR_M_VERSIONS = [
  null,
  { version: 1, total: 26, ecPerBlock: 10, g1Blocks: 1, g1Data: 16, g2Blocks: 0, g2Data: 0, align: [] },
  { version: 2, total: 44, ecPerBlock: 16, g1Blocks: 1, g1Data: 28, g2Blocks: 0, g2Data: 0, align: [6, 18] },
  { version: 3, total: 70, ecPerBlock: 26, g1Blocks: 1, g1Data: 44, g2Blocks: 0, g2Data: 0, align: [6, 22] },
  { version: 4, total: 100, ecPerBlock: 18, g1Blocks: 2, g1Data: 32, g2Blocks: 0, g2Data: 0, align: [6, 26] },
  { version: 5, total: 134, ecPerBlock: 24, g1Blocks: 2, g1Data: 43, g2Blocks: 0, g2Data: 0, align: [6, 30] },
  { version: 6, total: 172, ecPerBlock: 16, g1Blocks: 4, g1Data: 27, g2Blocks: 0, g2Data: 0, align: [6, 34] },
  { version: 7, total: 196, ecPerBlock: 18, g1Blocks: 4, g1Data: 31, g2Blocks: 0, g2Data: 0, align: [6, 22, 38] },
  { version: 8, total: 242, ecPerBlock: 22, g1Blocks: 2, g1Data: 38, g2Blocks: 2, g2Data: 39, align: [6, 24, 42] },
  { version: 9, total: 292, ecPerBlock: 22, g1Blocks: 3, g1Data: 36, g2Blocks: 2, g2Data: 37, align: [6, 26, 46] },
  { version: 10, total: 346, ecPerBlock: 26, g1Blocks: 4, g1Data: 43, g2Blocks: 1, g2Data: 44, align: [6, 28, 50] },
];

// GF(256) 乘法查找表（本原多项式 x^8 + x^4 + x^3 + x^2 + 1 = 0x11d）
const GF_EXP = new Uint8Array(512);
const GF_LOG = new Uint8Array(256);
(() => {
  let x = 1;
  for (let i = 0; i < 255; i++) {
    GF_EXP[i] = x;
    GF_LOG[x] = i;
    x <<= 1;
    if (x & 0x100) x ^= 0x11d;
  }
  for (let i = 255; i < 512; i++) {
    GF_EXP[i] = GF_EXP[i - 255];
  }
})();

function gfMul(a, b) {
  if (a === 0 || b === 0) return 0;
  return GF_EXP[GF_LOG[a] + GF_LOG[b]];
}

function rsGeneratorPoly(degree) {
  let poly = new Uint8Array([1]);
  for (let i = 0; i < degree; i++) {
    const next = new Uint8Array(poly.length + 1);
    const factor = GF_EXP[i];
    for (let j = 0; j < poly.length; j++) {
      next[j] ^= poly[j];
      next[j + 1] ^= gfMul(poly[j], factor);
    }
    poly = next;
  }
  return poly;
}

function rsComputeEcc(data, ecCount) {
  const gen = rsGeneratorPoly(ecCount);
  const rem = new Uint8Array(ecCount);
  for (const byte of data) {
    const factor = byte ^ rem[0];
    rem.copyWithin(0, 1);
    rem[ecCount - 1] = 0;
    for (let j = 0; j < ecCount; j++) {
      rem[j] ^= gfMul(gen[j + 1], factor);
    }
  }
  return rem;
}

function buildQrDataCodewords(bytes, spec) {
  const dataCapacity = spec.g1Blocks * spec.g1Data + spec.g2Blocks * spec.g2Data;
  const countBits = spec.version <= 9 ? 8 : 16;
  const bits = [];
  const pushBits = (val, len) => {
    for (let i = len - 1; i >= 0; i--) {
      bits.push((val >>> i) & 1);
    }
  };
  // Byte 模式指示符 0100
  pushBits(0b0100, 4);
  pushBits(bytes.length, countBits);
  for (const b of bytes) pushBits(b, 8);

  const maxBits = dataCapacity * 8;
  // 最多 4 位终止符 0000
  const termLen = Math.min(4, maxBits - bits.length);
  pushBits(0, termLen);
  while (bits.length % 8 !== 0) bits.push(0);

  const codewords = new Uint8Array(dataCapacity);
  let byteIdx = 0;
  for (let i = 0; i < bits.length; i += 8) {
    let b = 0;
    for (let j = 0; j < 8; j++) b = (b << 1) | bits[i + j];
    codewords[byteIdx++] = b;
  }
  // 标准交替填充码字 0xEC / 0x11
  let padToggle = 0;
  while (byteIdx < dataCapacity) {
    codewords[byteIdx++] = padToggle === 0 ? 0xec : 0x11;
    padToggle ^= 1;
  }
  return codewords;
}

function interleaveQrBlocks(dataCodewords, spec) {
  const dataBlocks = [];
  const ecBlocks = [];
  let offset = 0;
  for (let i = 0; i < spec.g1Blocks; i++) {
    const block = dataCodewords.subarray(offset, offset + spec.g1Data);
    offset += spec.g1Data;
    dataBlocks.push(block);
    ecBlocks.push(rsComputeEcc(block, spec.ecPerBlock));
  }
  for (let i = 0; i < spec.g2Blocks; i++) {
    const block = dataCodewords.subarray(offset, offset + spec.g2Data);
    offset += spec.g2Data;
    dataBlocks.push(block);
    ecBlocks.push(rsComputeEcc(block, spec.ecPerBlock));
  }

  const out = [];
  const maxDataLen = Math.max(spec.g1Data, spec.g2Data);
  for (let col = 0; col < maxDataLen; col++) {
    for (const block of dataBlocks) {
      if (col < block.length) out.push(block[col]);
    }
  }
  for (let col = 0; col < spec.ecPerBlock; col++) {
    for (const block of ecBlocks) {
      out.push(block[col]);
    }
  }
  return new Uint8Array(out);
}

function computeFormatBits(maskId) {
  // ECC Level M 的 2 位指示符为 00
  const data = (0b00 << 3) | (maskId & 0x7);
  let rem = data << 10;
  for (let i = 14; i >= 10; i--) {
    if ((rem >>> i) & 1) rem ^= 0x537 << (i - 10);
  }
  return ((data << 10) | rem) ^ 0x5412;
}

function computeVersionBits(version) {
  let rem = version << 12;
  for (let i = 17; i >= 12; i--) {
    if ((rem >>> i) & 1) rem ^= 0x1f25 << (i - 12);
  }
  return (version << 12) | rem;
}

function maskPredicate(maskId, r, c) {
  switch (maskId) {
    case 0:
      return (r + c) % 2 === 0;
    case 1:
      return r % 2 === 0;
    case 2:
      return c % 3 === 0;
    case 3:
      return (r + c) % 3 === 0;
    case 4:
      return (Math.floor(r / 2) + Math.floor(c / 3)) % 2 === 0;
    case 5:
      return ((r * c) % 2) + ((r * c) % 3) === 0;
    case 6:
      return (((r * c) % 2) + ((r * c) % 3)) % 2 === 0;
    case 7:
      return (((r + c) % 2) + ((r * c) % 3)) % 2 === 0;
    default:
      return false;
  }
}

function placeFormatInfo(grid, size, maskId) {
  const fmt = computeFormatBits(maskId);
  const bit = (idx) => (fmt >>> idx) & 1;

  // 左上角定位符外侧（bit 14 -> bit 0）
  const topLeftCoords = [
    [8, 0],
    [8, 1],
    [8, 2],
    [8, 3],
    [8, 4],
    [8, 5],
    [8, 7],
    [8, 8],
    [7, 8],
    [5, 8],
    [4, 8],
    [3, 8],
    [2, 8],
    [1, 8],
    [0, 8],
  ];
  for (let i = 0; i < 15; i++) {
    const [r, c] = topLeftCoords[i];
    grid[r][c] = bit(14 - i);
  }

  // 左下与右上冗余副本
  for (let i = 0; i < 7; i++) {
    grid[size - 1 - i][8] = bit(14 - i);
  }
  grid[size - 8][8] = 1; // 规范要求的固定暗模块
  for (let i = 0; i < 8; i++) {
    grid[8][size - 8 + i] = bit(7 - i);
  }
}

function computePenalty(grid, size) {
  let penalty = 0;

  // N1：同行或同列连续 5 个及以上同色模块
  for (let r = 0; r < size; r++) {
    let run = 1;
    for (let c = 1; c < size; c++) {
      if (grid[r][c] === grid[r][c - 1]) {
        run += 1;
      } else {
        if (run >= 5) penalty += 3 + (run - 5);
        run = 1;
      }
    }
    if (run >= 5) penalty += 3 + (run - 5);
  }
  for (let c = 0; c < size; c++) {
    let run = 1;
    for (let r = 1; r < size; r++) {
      if (grid[r][c] === grid[r - 1][c]) {
        run += 1;
      } else {
        if (run >= 5) penalty += 3 + (run - 5);
        run = 1;
      }
    }
    if (run >= 5) penalty += 3 + (run - 5);
  }

  // N2：2×2 同色块
  for (let r = 0; r < size - 1; r++) {
    for (let c = 0; c < size - 1; c++) {
      const v = grid[r][c];
      if (v === grid[r][c + 1] && v === grid[r + 1][c] && v === grid[r + 1][c + 1]) {
        penalty += 3;
      }
    }
  }

  // N3：类定位符伪图案（10111010000 或 00001011101）
  const p1 = [1, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0];
  const p2 = [0, 0, 0, 0, 1, 0, 1, 1, 1, 0, 1];
  const matchAtRow = (r, c, pat) => {
    for (let k = 0; k < 11; k++) if (grid[r][c + k] !== pat[k]) return false;
    return true;
  };
  const matchAtCol = (r, c, pat) => {
    for (let k = 0; k < 11; k++) if (grid[r + k][c] !== pat[k]) return false;
    return true;
  };
  for (let r = 0; r < size; r++) {
    for (let c = 0; c <= size - 11; c++) {
      if (matchAtRow(r, c, p1) || matchAtRow(r, c, p2)) penalty += 40;
    }
  }
  for (let c = 0; c < size; c++) {
    for (let r = 0; r <= size - 11; r++) {
      if (matchAtCol(r, c, p1) || matchAtCol(r, c, p2)) penalty += 40;
    }
  }

  // N4：暗模块占比偏离 50%
  let dark = 0;
  for (let r = 0; r < size; r++) {
    for (let c = 0; c < size; c++) dark += grid[r][c];
  }
  const pct = (dark * 100) / (size * size);
  const k = Math.floor(Math.abs(pct - 50) / 5);
  penalty += k * 10;

  return penalty;
}

/**
 * 将 UTF-8 字符串编码为二维码布尔矩阵（0=白，1=黑），自动挑选最小可用 Version（1–10，ECC M）。
 */
export function encodeQrMatrix(text) {
  const bytes = Buffer.from(String(text), "utf8");
  let spec = null;
  for (let v = 1; v < QR_M_VERSIONS.length; v++) {
    const candidate = QR_M_VERSIONS[v];
    const dataCapacity = candidate.g1Blocks * candidate.g1Data + candidate.g2Blocks * candidate.g2Data;
    const headerBits = 4 + (v <= 9 ? 8 : 16);
    const maxBytes = Math.floor((dataCapacity * 8 - headerBits) / 8);
    if (bytes.length <= maxBytes) {
      spec = candidate;
      break;
    }
  }
  if (!spec) {
    throw new Error(`二维码载荷过长（${bytes.length} 字节，上限 213 字节）`);
  }

  const size = 17 + 4 * spec.version;
  const baseGrid = Array.from({ length: size }, () => new Uint8Array(size));
  const isFunction = Array.from({ length: size }, () => new Uint8Array(size));

  const setFunc = (r, c, dark) => {
    if (r < 0 || r >= size || c < 0 || c >= size) return;
    baseGrid[r][c] = dark ? 1 : 0;
    isFunction[r][c] = 1;
  };

  // 1. 三个 7×7 定位符 + 1 格白边分隔符
  const drawFinder = (top, left) => {
    for (let dr = -1; dr <= 7; dr++) {
      for (let dc = -1; dc <= 7; dc++) {
        const r = top + dr;
        const c = left + dc;
        if (r < 0 || r >= size || c < 0 || c >= size) continue;
        const inBorder = dr === 0 || dr === 6 || dc === 0 || dc === 6;
        const inCenter = dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4;
        const inside = dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6;
        setFunc(r, c, inside && (inBorder || inCenter));
      }
    }
  };
  drawFinder(0, 0);
  drawFinder(0, size - 7);
  drawFinder(size - 7, 0);

  // 2. 时序图案（第 6 行与第 6 列）
  for (let i = 8; i < size - 8; i++) {
    setFunc(6, i, i % 2 === 0);
    setFunc(i, 6, i % 2 === 0);
  }

  // 3. 校正图形（Version >= 2，跳过与三个定位符重叠的位置）
  const align = spec.align;
  for (let i = 0; i < align.length; i++) {
    for (let j = 0; j < align.length; j++) {
      const isTopLeft = i === 0 && j === 0;
      const isTopRight = i === 0 && j === align.length - 1;
      const isBottomLeft = i === align.length - 1 && j === 0;
      if (isTopLeft || isTopRight || isBottomLeft) continue;
      const cr = align[i];
      const cc = align[j];
      for (let dr = -2; dr <= 2; dr++) {
        for (let dc = -2; dc <= 2; dc++) {
          const dist = Math.max(Math.abs(dr), Math.abs(dc));
          setFunc(cr + dr, cc + dc, dist === 2 || dist === 0);
        }
      }
    }
  }

  // 4. 预留格式信息区域与固定暗模块（掩码选定后填入具体值）
  for (let i = 0; i <= 8; i++) {
    if (i !== 6) {
      isFunction[8][i] = 1;
      isFunction[i][8] = 1;
    }
  }
  for (let i = 0; i < 8; i++) {
    isFunction[8][size - 1 - i] = 1;
    isFunction[size - 1 - i][8] = 1;
  }
  setFunc(size - 8, 8, true);

  // 5. 版本信息区域（Version >= 7）
  if (spec.version >= 7) {
    const verBits = computeVersionBits(spec.version);
    for (let i = 0; i < 18; i++) {
      const dark = Boolean((verBits >>> i) & 1);
      const a = Math.floor(i / 3);
      const b = size - 11 + (i % 3);
      setFunc(b, a, dark);
      setFunc(a, b, dark);
    }
  }

  // 6. 编码数据码字 + RS 纠错交织，并按规范 Z 字形从右下角往左上角填充
  const dataCodewords = buildQrDataCodewords(bytes, spec);
  const fullStream = interleaveQrBlocks(dataCodewords, spec);
  let bitIndex = 0;
  const totalBits = fullStream.length * 8;
  let upward = true;

  for (let right = size - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5; // 跳过垂直时序线第 6 列
    for (let step = 0; step < size; step++) {
      const r = upward ? size - 1 - step : step;
      for (let dx = 0; dx < 2; dx++) {
        const c = right - dx;
        if (isFunction[r][c]) continue;
        let bit = 0;
        if (bitIndex < totalBits) {
          bit = (fullStream[bitIndex >>> 3] >>> (7 - (bitIndex & 7))) & 1;
          bitIndex += 1;
        }
        baseGrid[r][c] = bit;
      }
    }
    upward = !upward;
  }

  // 7. 尝试 8 种掩码并选择罚分最低的矩阵
  let bestGrid = null;
  let bestPenalty = Infinity;
  for (let maskId = 0; maskId < 8; maskId++) {
    const candidate = baseGrid.map((row) => Uint8Array.from(row));
    for (let r = 0; r < size; r++) {
      for (let c = 0; c < size; c++) {
        if (!isFunction[r][c] && maskPredicate(maskId, r, c)) {
          candidate[r][c] ^= 1;
        }
      }
    }
    placeFormatInfo(candidate, size, maskId);
    const penalty = computePenalty(candidate, size);
    if (penalty < bestPenalty) {
      bestPenalty = penalty;
      bestGrid = candidate;
    }
  }

  return { version: spec.version, size, matrix: bestGrid };
}

/**
 * 渲染紧凑、高对比度的 SVG 二维码（内置 4 模块静区，白底黑码，深色模式下同样清晰可扫）。
 */
export function renderQrSvg(text, { quietZone = 4 } = {}) {
  const { size, matrix } = encodeQrMatrix(text);
  const full = size + quietZone * 2;
  const segments = [];
  for (let r = 0; r < size; r++) {
    let c = 0;
    while (c < size) {
      if (matrix[r][c] === 0) {
        c += 1;
        continue;
      }
      const start = c;
      while (c < size && matrix[r][c] === 1) c += 1;
      const runLen = c - start;
      segments.push(`M${start + quietZone} ${r + quietZone}h${runLen}v1h-${runLen}z`);
    }
  }
  return (
    `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${full} ${full}" ` +
    `shape-rendering="crispEdges" role="img" aria-label="TOTP 二维码">` +
    `<rect width="${full}" height="${full}" fill="#ffffff"/>` +
    `<path fill="#111318" d="${segments.join("")}"/>` +
    `</svg>`
  );
}
