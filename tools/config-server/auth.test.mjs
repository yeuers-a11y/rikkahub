import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import {
  ADMIN_CSRF_HEADER,
  ADMIN_SESSION_COOKIE,
  buildClearSessionCookie,
  buildOtpAuthUri,
  buildSessionCookie,
  decodeBase32,
  encodeBase32,
  encodeQrMatrix,
  formatBase32ForDisplay,
  generateTotpCode,
  generateTotpSecret,
  isSecureRequest,
  parseCookies,
  renderQrSvg,
  signSessionToken,
  totpStep,
  verifySameOriginCsrf,
  verifySessionToken,
  verifyTotpCode,
} from "./auth.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SERVER_ENTRY = path.join(HERE, "server.mjs");

// RFC 6238 Appendix B 官方 SHA-1 测试密钥："12345678901234567890"
const RFC6238_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

test("Base32 编解码往返一致，并严格拒绝非法字符", () => {
  const raw = Buffer.from("12345678901234567890", "ascii");
  assert.equal(encodeBase32(raw), RFC6238_SECRET);
  assert.deepEqual(decodeBase32(RFC6238_SECRET), raw);
  assert.deepEqual(decodeBase32("gezd gnbv-gy3t qojq gezd gnbv gy3t qojq==="), raw);
  assert.equal(formatBase32ForDisplay("ABCDEFGH"), "ABCD EFGH");
  assert.throws(() => decodeBase32("INVALID0189"), /非法 Base32 字符/);
  assert.throws(() => decodeBase32("   "), /不能为空/);
});

test("TOTP 符合 RFC 6238 Appendix B 官方 SHA-1 测试向量", () => {
  // RFC 6238 Appendix B 的 8 位向量取后 6 位即为 6 位 TOTP
  const vectors = [
    [59, "287082"],
    [1111111109, "081804"],
    [1111111111, "050471"],
    [1234567890, "005924"],
    [2000000000, "279037"],
  ];
  for (const [sec, expected] of vectors) {
    assert.equal(generateTotpCode(RFC6238_SECRET, { nowMs: sec * 1000 }), expected);
  }
});

test("verifyTotpCode 支持 ±1 步时钟容错、格式归一化与单调时间步防重放", () => {
  const nowMs = 1_700_000_000_000;
  const curStep = totpStep(nowMs);
  const prevCode = generateTotpCode(RFC6238_SECRET, { step: curStep - 1 });
  const curCode = generateTotpCode(RFC6238_SECRET, { step: curStep });
  const nextCode = generateTotpCode(RFC6238_SECRET, { step: curStep + 1 });
  const tooOldCode = generateTotpCode(RFC6238_SECRET, { step: curStep - 2 });
  const tooNewCode = generateTotpCode(RFC6238_SECRET, { step: curStep + 2 });

  // 容忍空格和连字符
  assert.deepEqual(
    verifyTotpCode(RFC6238_SECRET, `${curCode.slice(0, 3)} ${curCode.slice(3)}`, { nowMs }),
    { valid: true, step: curStep },
  );
  assert.deepEqual(
    verifyTotpCode(RFC6238_SECRET, `${prevCode.slice(0, 3)}-${prevCode.slice(3)}`, { nowMs }),
    { valid: true, step: curStep - 1 },
  );
  assert.deepEqual(verifyTotpCode(RFC6238_SECRET, nextCode, { nowMs }), {
    valid: true,
    step: curStep + 1,
  });

  // 超出 ±1 步窗口拒绝
  assert.equal(verifyTotpCode(RFC6238_SECRET, tooOldCode, { nowMs }).valid, false);
  assert.equal(verifyTotpCode(RFC6238_SECRET, tooNewCode, { nowMs }).valid, false);

  // 防重放：已消费过 curStep 后，同一步及更早时间步全部拒绝，仅允许更新的时间步
  assert.equal(verifyTotpCode(RFC6238_SECRET, prevCode, { nowMs, minStep: curStep }).valid, false);
  assert.equal(verifyTotpCode(RFC6238_SECRET, curCode, { nowMs, minStep: curStep }).valid, false);
  assert.deepEqual(verifyTotpCode(RFC6238_SECRET, nextCode, { nowMs, minStep: curStep }), {
    valid: true,
    step: curStep + 1,
  });

  // 非法输入
  assert.equal(verifyTotpCode(RFC6238_SECRET, "12345", { nowMs }).valid, false);
  assert.equal(verifyTotpCode(RFC6238_SECRET, "abcdef", { nowMs }).valid, false);
});

test("buildOtpAuthUri 与本地 SVG 二维码编码输出合规结构", () => {
  const secret = generateTotpSecret();
  assert.equal(secret.length, 32);
  const uri = buildOtpAuthUri({ secret, issuer: "RikkaHub", account: "admin" });
  assert.ok(uri.startsWith("otpauth://totp/RikkaHub:admin?"));
  assert.ok(uri.includes(`secret=${secret}`));
  assert.ok(uri.includes("issuer=RikkaHub"));
  assert.ok(uri.includes("digits=6"));
  assert.ok(uri.includes("period=30"));

  const qr = encodeQrMatrix(uri);
  assert.ok(qr.version >= 1 && qr.version <= 10);
  assert.equal(qr.size, 17 + 4 * qr.version);
  // 左上角定位符 7×7 外框应为暗模块
  assert.equal(qr.matrix[0][0], 1);
  assert.equal(qr.matrix[0][6], 1);
  assert.equal(qr.matrix[6][0], 1);
  assert.equal(qr.matrix[3][3], 1);
  assert.equal(qr.matrix[1][1], 0);

  const svg = renderQrSvg(uri);
  assert.ok(svg.startsWith("<svg "));
  assert.ok(svg.includes('fill="#ffffff"'));
  assert.ok(svg.includes("<path "));
  assert.throws(() => encodeQrMatrix("A".repeat(300)), /载荷过长/);
});

test("签名会话 Cookie 支持验签、篡改拒绝、过期、代数吊销与单会话吊销", () => {
  const secret = "a".repeat(64);
  const nowMs = Date.parse("2026-12-31T12:00:00.000Z");
  const iat = Math.floor(nowMs / 1000);
  const exp = iat + 30 * 86400;
  const token = signSessionToken({ sid: "sid-1", gen: 2, method: "totp", iat, exp }, secret);

  const ok = verifySessionToken(token, secret, { expectedGen: 2, nowMs });
  assert.equal(ok.valid, true);
  assert.equal(ok.payload.sid, "sid-1");
  assert.equal(ok.payload.m, "totp");

  // 篡改签名或换密钥拒绝
  assert.equal(verifySessionToken(`${token}x`, secret, { expectedGen: 2, nowMs }).valid, false);
  assert.equal(verifySessionToken(token, "b".repeat(64), { expectedGen: 2, nowMs }).valid, false);
  // 会话代数不匹配（换绑/下线全部设备）拒绝
  assert.equal(verifySessionToken(token, secret, { expectedGen: 3, nowMs }).valid, false);
  // 单会话吊销（退出登录）拒绝
  assert.equal(
    verifySessionToken(token, secret, {
      expectedGen: 2,
      revokedSessions: { "sid-1": exp * 1000 },
      nowMs,
    }).valid,
    false,
  );
  // 过期拒绝
  assert.equal(verifySessionToken(token, secret, { expectedGen: 2, nowMs: (exp + 1) * 1000 }).valid, false);

  const cookie = buildSessionCookie(token, { maxAgeSeconds: 3600, secure: true });
  assert.ok(cookie.includes(`${ADMIN_SESSION_COOKIE}=`));
  assert.ok(cookie.includes("HttpOnly"));
  assert.ok(cookie.includes("SameSite=Lax"));
  assert.ok(cookie.includes("Secure"));
  assert.equal(parseCookies(cookie)[ADMIN_SESSION_COOKIE], token);

  const cleared = buildClearSessionCookie({ secure: false });
  assert.ok(cleared.includes("Max-Age=0"));
  assert.ok(!cleared.includes("Secure"));
});

test("isSecureRequest 仅在可信反代下采信 X-Forwarded-Proto，verifySameOriginCsrf 拦截跨站写请求", () => {
  const proxies = new Set(["127.0.0.1"]);
  assert.equal(isSecureRequest({ socket: { encrypted: true } }, new Set()), true);
  assert.equal(
    isSecureRequest(
      { socket: { remoteAddress: "::ffff:127.0.0.1" }, headers: { "x-forwarded-proto": "https" } },
      proxies,
    ),
    true,
  );
  // 非可信来源伪造 X-Forwarded-Proto 不采信
  assert.equal(
    isSecureRequest(
      { socket: { remoteAddress: "203.0.113.10" }, headers: { "x-forwarded-proto": "https" } },
      proxies,
    ),
    false,
  );

  // CSRF 校验
  assert.equal(verifySameOriginCsrf({ method: "GET", headers: {} }).ok, true);
  assert.equal(verifySameOriginCsrf({ method: "POST", headers: { host: "setup.xins.live" } }).ok, false);
  assert.equal(
    verifySameOriginCsrf({
      method: "POST",
      headers: {
        host: "setup.xins.live",
        origin: "https://evil.example",
        [ADMIN_CSRF_HEADER]: "1",
      },
    }).ok,
    false,
  );
  assert.equal(
    verifySameOriginCsrf({
      method: "POST",
      headers: {
        host: "setup.xins.live",
        "sec-fetch-site": "cross-site",
        [ADMIN_CSRF_HEADER]: "1",
      },
    }).ok,
    false,
  );
  assert.equal(
    verifySameOriginCsrf({
      method: "POST",
      headers: {
        host: "setup.xins.live",
        origin: "https://setup.xins.live",
        "sec-fetch-site": "same-origin",
        [ADMIN_CSRF_HEADER]: "1",
      },
    }).ok,
    true,
  );
});

async function startTempServer(tmpDir, extraEnv = {}) {
  const env = {
    ...process.env,
    HOST: "127.0.0.1",
    PORT: "0",
    CONFIG: path.join(tmpDir, "rikkahub.json"),
    USERS: path.join(tmpDir, "users.json"),
    SKILLS_DIR: path.join(tmpDir, "skills"),
    ADMIN_PASSWORD_FILE: path.join(tmpDir, "admin-password.txt"),
    ADMIN_AUTH_FILE: path.join(tmpDir, "admin-auth.json"),
    ADMIN_PASSWORD: "init-password-123",
    TRUSTED_PROXIES: "127.0.0.1,::1",
    ...extraEnv,
  };
  const child = spawn(process.execPath, [SERVER_ENTRY], {
    env,
    stdio: ["ignore", "pipe", "pipe"],
  });

  const port = await new Promise((resolve, reject) => {
    let stdout = "";
    let stderr = "";
    const timer = setTimeout(() => reject(new Error(`启动超时\nstdout=${stdout}\nstderr=${stderr}`)), 8000);
    child.stdout.on("data", (chunk) => {
      stdout += chunk.toString("utf8");
      const m = stdout.match(/管理页:\s+http:\/\/127\.0\.0\.1:(\d+)\//);
      if (m) {
        clearTimeout(timer);
        resolve(Number(m[1]));
      }
    });
    child.stderr.on("data", (chunk) => {
      stderr += chunk.toString("utf8");
    });
    child.once("exit", (code) => {
      clearTimeout(timer);
      reject(new Error(`子进程提前退出 code=${code}\nstdout=${stdout}\nstderr=${stderr}`));
    });
  });

  return {
    baseUrl: `http://127.0.0.1:${port}`,
    stop: () =>
      new Promise((resolve) => {
        if (child.exitCode !== null) return resolve();
        child.once("exit", () => resolve());
        child.kill("SIGTERM");
      }),
  };
}

function extractSessionCookie(res) {
  const header = res.headers.get("set-cookie") ?? "";
  const m = header.match(new RegExp(`${ADMIN_SESSION_COOKIE}=([^;]+)`));
  return m ? `${ADMIN_SESSION_COOKIE}=${m[1]}` : "";
}

test("端到端认证生命周期：初始密码登录 → 扫码绑定 TOTP → 停用旧密码 → 防重放 → 重启保活 → 退出与 --reset-totp", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "rikkahub-auth-test-"));
  let srv = await startTempServer(tmpDir);
  try {
    // 1. 未登录时：/ 返回独立登录页，/app.js 与 /api/config 拒绝且不返回 Basic 弹框头
    const loginPageRes = await fetch(`${srv.baseUrl}/`);
    assert.equal(loginPageRes.status, 200);
    assert.ok((await loginPageRes.text()).includes('id="form-totp"'));

    const appJsUnauth = await fetch(`${srv.baseUrl}/app.js`);
    assert.equal(appJsUnauth.status, 401);
    assert.equal(appJsUnauth.headers.get("www-authenticate"), null);

    const cfgUnauth = await fetch(`${srv.baseUrl}/api/config`);
    assert.equal(cfgUnauth.status, 401);

    // 静态样式表与客户端识别码接口保持约定行为
    assert.equal((await fetch(`${srv.baseUrl}/app.css`)).status, 200);
    assert.equal((await fetch(`${srv.baseUrl}/rikkahub.json`)).status, 401);

    const statusUnauth = await (await fetch(`${srv.baseUrl}/api/auth/status`)).json();
    assert.deepEqual(statusUnauth, { authenticated: false, mode: "password", sessionTtlDays: 30 });

    // 2. CSRF 防护：缺少 X-RikkaHub-Admin 头被拒绝
    const csrfBlocked = await fetch(`${srv.baseUrl}/api/auth/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ password: "init-password-123" }),
    });
    assert.equal(csrfBlocked.status, 403);

    // 3. 错误密码拒绝，正确初始密码签发 30 天 HttpOnly 会话 Cookie
    const wrongPw = await fetch(`${srv.baseUrl}/api/auth/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1" },
      body: JSON.stringify({ password: "wrong" }),
    });
    assert.equal(wrongPw.status, 401);

    const pwLogin = await fetch(`${srv.baseUrl}/api/auth/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1" },
      body: JSON.stringify({ password: "init-password-123" }),
    });
    assert.equal(pwLogin.status, 200);
    const pwSetCookie = pwLogin.headers.get("set-cookie") ?? "";
    assert.ok(pwSetCookie.includes("HttpOnly"));
    assert.ok(pwSetCookie.includes("SameSite=Lax"));
    assert.ok(pwSetCookie.includes(`Max-Age=${30 * 86400}`));
    const pwCookie = extractSessionCookie(pwLogin);
    assert.ok(pwCookie);

    // 登录后 / 返回控制台主页面，/app.js 与 /api/config 均放行
    const consoleHtml = await (await fetch(`${srv.baseUrl}/`, { headers: { Cookie: pwCookie } })).text();
    assert.ok(consoleHtml.includes('src="/app.js"'));
    assert.equal((await fetch(`${srv.baseUrl}/app.js`, { headers: { Cookie: pwCookie } })).status, 200);
    assert.equal((await fetch(`${srv.baseUrl}/api/config`, { headers: { Cookie: pwCookie } })).status, 200);

    // 4. 发起 TOTP 绑定：拿到本地生成的 SVG 二维码与密钥
    const setupRes = await fetch(`${srv.baseUrl}/api/auth/totp/setup`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1", Cookie: pwCookie },
      body: JSON.stringify({}),
    });
    assert.equal(setupRes.status, 200);
    const setupData = await setupRes.json();
    assert.equal(setupData.rotating, false);
    assert.equal(setupData.secret.length, 32);
    assert.ok(setupData.qrSvg.startsWith("<svg "));

    // 错误 6 位码不能激活 TOTP
    const badConfirm = await fetch(`${srv.baseUrl}/api/auth/totp/confirm`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1", Cookie: pwCookie },
      body: JSON.stringify({ code: "000000" }),
    });
    // 极小概率 000000 恰好碰巧命中时跳过该断点的错误断言
    const curStep = totpStep();
    const codeAtStep0 = generateTotpCode(setupData.secret, { step: curStep });
    if (codeAtStep0 !== "000000") {
      assert.equal(badConfirm.status, 400);
    }

    // 用当前步的合法 6 位码确认绑定
    const confirmRes = await fetch(`${srv.baseUrl}/api/auth/totp/confirm`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1", Cookie: pwCookie },
      body: JSON.stringify({ code: codeAtStep0 }),
    });
    assert.equal(confirmRes.status, 200);
    const totpCookie = extractSessionCookie(confirmRes);
    assert.ok(totpCookie);

    // 激活 TOTP 后：旧密码会话立即失效，新 TOTP 会话有效，且旧密码登录彻底停用
    assert.equal((await fetch(`${srv.baseUrl}/api/config`, { headers: { Cookie: pwCookie } })).status, 401);
    assert.equal((await fetch(`${srv.baseUrl}/api/config`, { headers: { Cookie: totpCookie } })).status, 200);

    const statusAfterBind = await (await fetch(`${srv.baseUrl}/api/auth/status`)).json();
    assert.equal(statusAfterBind.mode, "totp");

    const pwRejected = await fetch(`${srv.baseUrl}/api/auth/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1" },
      body: JSON.stringify({ password: "init-password-123" }),
    });
    assert.equal(pwRejected.status, 401);

    // 5. 防重放：刚刚确认用过的同一步动态码不能再次用来登录
    const replayLogin = await fetch(`${srv.baseUrl}/api/auth/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1" },
      body: JSON.stringify({ code: codeAtStep0 }),
    });
    assert.equal(replayLogin.status, 401);

    // 用 step + 1（仍在 ±1 窗口内且严格递增）完成一次新的 TOTP 登录，并验证可信反代 HTTPS 下附加 Secure 标记
    const codeAtStepPlus1 = generateTotpCode(setupData.secret, { step: curStep + 1 });
    const totpLogin = await fetch(`${srv.baseUrl}/api/auth/login`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        [ADMIN_CSRF_HEADER]: "1",
        "X-Forwarded-Proto": "https",
      },
      body: JSON.stringify({ code: codeAtStepPlus1 }),
    });
    assert.equal(totpLogin.status, 200);
    assert.ok((totpLogin.headers.get("set-cookie") ?? "").includes("; Secure"));
    const secondDeviceCookie = extractSessionCookie(totpLogin);
    assert.ok(secondDeviceCookie);

    // 已启用状态下发起换绑必须提供有效当前动态码，缺码时拒绝
    const rotateWithoutCode = await fetch(`${srv.baseUrl}/api/auth/totp/setup`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1", Cookie: totpCookie },
      body: JSON.stringify({}),
    });
    assert.equal(rotateWithoutCode.status, 400);

    // 6. 重启服务后：持久化 sessionSecret 保证已登录 Cookie 仍有效，且已用步数防重放跨重启生效
    await srv.stop();
    srv = await startTempServer(tmpDir);

    assert.equal((await fetch(`${srv.baseUrl}/api/config`, { headers: { Cookie: totpCookie } })).status, 200);
    assert.equal(
      (await fetch(`${srv.baseUrl}/api/config`, { headers: { Cookie: secondDeviceCookie } })).status,
      200,
    );
    const replayAfterRestart = await fetch(`${srv.baseUrl}/api/auth/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1" },
      body: JSON.stringify({ code: codeAtStepPlus1 }),
    });
    assert.equal(replayAfterRestart.status, 401);

    // 7. 下线其他设备：保留当前调用方的新 Cookie，另一台设备的 Cookie 立即失效
    const revokeAllRes = await fetch(`${srv.baseUrl}/api/auth/revoke-all`, {
      method: "POST",
      headers: { [ADMIN_CSRF_HEADER]: "1", Cookie: totpCookie },
    });
    assert.equal(revokeAllRes.status, 200);
    const refreshedCookie = extractSessionCookie(revokeAllRes);
    assert.equal(
      (await fetch(`${srv.baseUrl}/api/config`, { headers: { Cookie: secondDeviceCookie } })).status,
      401,
    );
    assert.equal((await fetch(`${srv.baseUrl}/api/config`, { headers: { Cookie: refreshedCookie } })).status, 200);

    // 8. 退出登录：服务端持久化吊销该 sid，旧 Cookie 不能再重放
    const logoutRes = await fetch(`${srv.baseUrl}/api/auth/logout`, {
      method: "POST",
      headers: { [ADMIN_CSRF_HEADER]: "1", Cookie: refreshedCookie },
    });
    assert.equal(logoutRes.status, 200);
    assert.ok((logoutRes.headers.get("set-cookie") ?? "").includes("Max-Age=0"));
    assert.equal((await fetch(`${srv.baseUrl}/api/config`, { headers: { Cookie: refreshedCookie } })).status, 401);

    // 9. SSH 救急命令 --reset-totp：清空 TOTP 绑定并回退到初始密码模式
    await srv.stop();
    await new Promise((resolve, reject) => {
      const cli = spawn(process.execPath, [SERVER_ENTRY, "--reset-totp"], {
        env: {
          ...process.env,
          CONFIG: path.join(tmpDir, "rikkahub.json"),
          ADMIN_AUTH_FILE: path.join(tmpDir, "admin-auth.json"),
        },
        stdio: ["ignore", "pipe", "pipe"],
      });
      cli.once("exit", (code) => (code === 0 ? resolve() : reject(new Error(`--reset-totp exit ${code}`))));
    });
    srv = await startTempServer(tmpDir);
    const statusAfterReset = await (await fetch(`${srv.baseUrl}/api/auth/status`)).json();
    assert.equal(statusAfterReset.mode, "password");
  } finally {
    await srv.stop();
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("环境变量 ADMIN_TOTP_SECRET 托管模式直接启用 TOTP 并禁止页面修改与旧密码登录", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "rikkahub-env-totp-test-"));
  const envSecret = generateTotpSecret();
  const srv = await startTempServer(tmpDir, { ADMIN_TOTP_SECRET: envSecret });
  try {
    const st = await (await fetch(`${srv.baseUrl}/api/auth/status`)).json();
    assert.equal(st.mode, "totp");

    // 旧密码直接被拒绝
    const pwRes = await fetch(`${srv.baseUrl}/api/auth/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1" },
      body: JSON.stringify({ password: "init-password-123" }),
    });
    assert.equal(pwRes.status, 401);

    // 用 envSecret 生成当前 TOTP 登录成功
    const code = generateTotpCode(envSecret);
    const loginRes = await fetch(`${srv.baseUrl}/api/auth/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1" },
      body: JSON.stringify({ code }),
    });
    assert.equal(loginRes.status, 200);
    const cookie = extractSessionCookie(loginRes);

    // 托管状态下禁止页面发起换绑
    const setupRes = await fetch(`${srv.baseUrl}/api/auth/totp/setup`, {
      method: "POST",
      headers: { "Content-Type": "application/json", [ADMIN_CSRF_HEADER]: "1", Cookie: cookie },
      body: JSON.stringify({}),
    });
    assert.equal(setupRes.status, 400);
  } finally {
    await srv.stop();
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});
