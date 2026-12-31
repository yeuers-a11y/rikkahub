// 远程配置后台的纯函数自检：node --test tools/config-server/
//
// 覆盖三处最容易改坏、又最不容易在界面上看出来的逻辑：
// 配置校验、按用户合并覆盖、识别码试错限流。

import assert from "node:assert/strict";
import test from "node:test";

import {
  applyUserOverrides,
  assignWorkspaceDirs,
  buildEffectiveUserConfig,
  chargeAdminAuthFailure,
  clearAdminAuthFailure,
  CODE_HARD_MAX_DAYS,
  CODE_TTL_DAYS,
  codeState,
  forwardedIp,
  generateUserCode,
  isAdminRateLimited,
  KEY_PATTERN,
  maskSensitiveConfig,
  MAX_ADMIN_FAILS_PER_WINDOW,
  MAX_GLOBAL_ADMIN_FAILS_PER_WINDOW,
  MAX_GLOBAL_FAILS_PER_HOUR,
  chargeInvalidAttempt,
  normalizeMcpUrl,
  normalizeMcpServers,
  resetAdminAuthFailures,
  resolveRemoteDir,
  sanitize,
  slugify,
  touchUser,
  validate,
} from "./server.mjs";

const DAY = 24 * 60 * 60 * 1000;

const baseConfig = () => ({
  schemaVersion: 1,
  version: 3,
  providers: [
    {
      key: "gateway",
      type: "openai",
      name: "网关",
      baseUrl: "https://gw.example.com/v1",
      apiKey: "sk-test",
      models: [{ key: "m1", modelId: "glm-4.6", abilities: ["tool"] }],
    },
  ],
  mcpServers: [
    {
      key: "search",
      type: "streamable_http",
      name: "内部搜索",
      url: "https://mcp.example.com/mcp",
      headers: [{ name: "Authorization", value: "Bearer 公共" }],
    },
  ],
  assistants: [
    { key: "default", name: "助手", providerKey: "gateway", modelKey: "m1", mcpServerKeys: ["search"] },
  ],
  defaults: { chatModel: { providerKey: "gateway", modelKey: "m1" } },
});

test("合法配置通过校验", () => {
  assert.deepEqual(validate(baseConfig()), []);
});

test("key 含分隔符会被拒绝（否则管理页按 . 拼路径会改错地方）", () => {
  for (const bad of ["a.b", "a|b", "带中文", "has space"]) {
    const config = baseConfig();
    config.mcpServers[0].key = bad;
    const errors = validate(config);
    assert.ok(
      errors.some((error) => error.includes("只能包含字母、数字")),
      `key ${bad} 应该被拒绝，实际：${errors.join(" | ")}`,
    );
  }
  assert.ok(KEY_PATTERN.test("mcp-20435"));
  assert.ok(KEY_PATTERN.test("xins_gateway"));
});

test("MCP 地址必须是 http/https", () => {
  const config = baseConfig();
  config.mcpServers[0].url = "file:///etc/passwd";
  assert.ok(validate(config).some((error) => error.includes("必须以 http")));
});

test("MCP enabledTools 白名单支持去重保留，非数组或空工具名会被拒绝", () => {
  const config = baseConfig();
  config.mcpServers[0].enabledTools = ["tool_a", " tool_b ", "tool_a", ""];
  const cleaned = sanitize(config);
  assert.deepEqual(cleaned.mcpServers[0].enabledTools, ["tool_a", "tool_b"]);
  assert.deepEqual(validate(cleaned), []);

  // 空数组是合法白名单（表示禁用该 MCP 全部工具），不应被删掉
  config.mcpServers[0].enabledTools = [];
  const emptyCleaned = sanitize(config);
  assert.deepEqual(emptyCleaned.mcpServers[0].enabledTools, []);
  assert.deepEqual(validate(emptyCleaned), []);

  // 非法值被 validate 拦截
  const bad = baseConfig();
  bad.mcpServers[0].enabledTools = [""];
  assert.ok(validate(bad).some((error) => error.includes("enabledTools")));
});

test("引用断裂的助手会被拒绝", () => {
  const config = baseConfig();
  config.assistants[0].modelKey = "不存在";
  assert.ok(validate(config).some((error) => error.includes("模型")));
});

test("defaults.fallbackChatModels 支持有序去重、过滤主模型并校验引用存在", () => {
  const config = baseConfig();
  config.providers[0].models.push({ key: "m2", modelId: "gpt-backup", displayName: "Backup" });
  config.defaults.fallbackChatModels = [
    { providerKey: "gateway", modelKey: "m1" }, // 与主模型重复，应被清掉
    { providerKey: "gateway", modelKey: "m2" },
    { providerKey: "gateway", modelKey: "m2" }, // 重复备用去重
    { providerKey: "", modelKey: "" }, // 空项忽略
  ];
  const cleaned = sanitize(config);
  assert.deepEqual(cleaned.defaults.fallbackChatModels, [{ providerKey: "gateway", modelKey: "m2" }]);
  assert.deepEqual(validate(cleaned), []);

  const broken = baseConfig();
  broken.defaults.fallbackChatModels = [{ providerKey: "gateway", modelKey: "missing" }];
  assert.ok(validate(broken).some((error) => error.includes("fallbackChatModels[0]")));
});

test("sanitize 遇到非数组字段退化成空数组，而不是抛异常", () => {
  const cleaned = sanitize({ schemaVersion: 1, version: 1, providers: null, mcpServers: "x", assistants: 5 });
  assert.deepEqual(cleaned.providers, []);
  assert.deepEqual(cleaned.mcpServers, []);
  assert.deepEqual(cleaned.assistants, []);
});

test("sanitize 丢掉协议外的字段", () => {
  const config = baseConfig();
  config.assistants[0].temperature = 0.9;
  config.providers[0].unknown = "x";
  const cleaned = sanitize(config);
  assert.equal(cleaned.assistants[0].temperature, undefined);
  assert.equal(cleaned.providers[0].unknown, undefined);
});

test("用户覆盖按 MCP 条目替换请求头，其余保持基础配置", () => {
  const merged = applyUserOverrides(baseConfig(), {
    overrides: { mcpServers: { search: { headers: [{ name: "Authorization", value: "Bearer 私人" }] } } },
  });
  assert.deepEqual(merged.mcpServers[0].headers, [{ name: "Authorization", value: "Bearer 私人" }]);
  assert.equal(merged.mcpServers[0].url, "https://mcp.example.com/mcp");
  // 深拷贝：不能污染基础配置
  assert.equal(baseConfig().mcpServers[0].headers[0].value, "Bearer 公共");
});

test("用户覆盖里不存在的条目 key 会被忽略", () => {
  const merged = applyUserOverrides(baseConfig(), {
    overrides: { mcpServers: { nope: { headers: [] } } },
  });
  assert.equal(merged.mcpServers.length, 1);
});

test("同一个 IP 连续试错超过限额后会被封", () => {
  const ip = "test-ip-block";
  // 前 20 次还在限额内，只是记了失败
  for (let i = 0; i < 20; i++) assert.equal(chargeInvalidAttempt(ip), true);
  // 第 21 次开始直接被拒
  assert.equal(chargeInvalidAttempt(ip), false);
});

test("陌生 IP 不受别的 IP 封禁影响", () => {
  assert.equal(chargeInvalidAttempt("test-ip-fresh"), true);
});

test("首次使用时补上签发时间和到期时间", () => {
  const user = { name: "张三", version: 0, overrides: {} };
  const now = Date.parse("2026-01-01T00:00:00.000Z");
  assert.equal(codeState(user, now).expiresAt, null);
  assert.equal(touchUser(user, "1.2.3.4", now), true);
  const state = codeState(user, now);
  assert.equal(state.expiresAt, now + CODE_TTL_DAYS * DAY);
  assert.equal(codeState(user, now).expired, false);
  assert.equal(user.lastIp, "1.2.3.4");
  assert.equal(user.lastUsedAt, new Date(now).toISOString());
});

test("剩余有效期充足时不续期、不写盘", () => {
  const now = Date.parse("2026-01-01T00:00:00.000Z");
  const user = {
    codeIssuedAt: new Date(now).toISOString(),
    codeExpiresAt: new Date(now + CODE_TTL_DAYS * DAY).toISOString(),
    lastUsedAt: new Date(now).toISOString(),
    lastIp: "1.2.3.4",
  };
  const before = user.codeExpiresAt;
  assert.equal(touchUser(user, "1.2.3.4", now), false);
  assert.equal(user.codeExpiresAt, before);
});

test("临近到期时自动续期，码值不变", () => {
  const now = Date.parse("2026-01-01T00:00:00.000Z");
  const user = {
    codeIssuedAt: new Date(now - 80 * DAY).toISOString(),
    codeExpiresAt: new Date(now + 5 * DAY).toISOString(),
    lastUsedAt: new Date(now).toISOString(),
  };
  assert.equal(touchUser(user, "1.2.3.4", now), true);
  assert.equal(Date.parse(user.codeExpiresAt), now + CODE_TTL_DAYS * DAY);
});

test("续期不会超过签发起算的硬上限", () => {
  const now = Date.parse("2026-01-01T00:00:00.000Z");
  const issuedAt = now - (CODE_HARD_MAX_DAYS - 10) * DAY;
  const user = {
    codeIssuedAt: new Date(issuedAt).toISOString(),
    codeExpiresAt: new Date(now + 5 * DAY).toISOString(),
    lastUsedAt: new Date(now).toISOString(),
  };
  touchUser(user, "1.2.3.4", now);
  assert.equal(Date.parse(user.codeExpiresAt), issuedAt + CODE_HARD_MAX_DAYS * DAY);
});

test("过期的识别码会被判定为 expired", () => {
  const now = Date.parse("2026-01-01T00:00:00.000Z");
  const user = { codeExpiresAt: new Date(now - 1).toISOString() };
  assert.equal(codeState(user, now).expired, true);
  assert.equal(codeState({}, now).expired, false);
});

test("X-Forwarded-For 取右侧真实地址，客户端伪造的左侧不起作用", () => {
  const trusted = new Set(["127.0.0.1"]);
  assert.equal(forwardedIp("1.2.3.4, 5.6.7.8", trusted), "5.6.7.8");
  // 多级可信代理：跳过右侧的可信地址，取第一个不可信来源
  assert.equal(forwardedIp("9.9.9.9, ::ffff:5.6.7.8, 127.0.0.1", trusted), "5.6.7.8");
  // 没有代理写入时退回 socket 地址，而不是空
  assert.equal(forwardedIp(undefined, trusted), null);
  assert.equal(forwardedIp("", trusted), null);
});

test("生成识别码时跳过已作废的码", () => {
  // 把 6 位码空间占满（含已作废的那些），就一个也生成不出来
  const taken = [];
  for (let i = 100000; i < 1000000; i++) taken.push(String(i));
  assert.equal(generateUserCode({}, taken), null);
  // 只占用一部分时，生成出来的码不会落在已占用的那批里
  const used = { "123456": {} };
  for (let i = 0; i < 50; i++) {
    const code = generateUserCode(used, ["654321"]);
    assert.ok(code);
    assert.equal(Object.hasOwn(used, code), false);
  }
});

/* ---------- 工作区 ---------- */
const workspaceConfig = () => ({
  ...baseConfig(),
  workspaces: [
    {
      key: "dev-box",
      locked: true,
      enabled: true,
      name: "研发机器",
      type: "ssh",
      host: "10.0.0.5",
      port: 22,
      username: "deploy",
      authType: "password",
      password: "secret",
      remoteRoot: "/srv/rikkahub",
      remoteDirNaming: "code",
    },
  ],
});

test("合法的工作区配置通过校验", () => {
  assert.deepEqual(validate(workspaceConfig()), []);
});

test("工作区缺主机、用户名或根目录会被拒绝", () => {
  const config = workspaceConfig();
  delete config.workspaces[0].host;
  delete config.workspaces[0].username;
  delete config.workspaces[0].remoteRoot;
  const errors = validate(config);
  assert.ok(errors.some((error) => error.includes("host 不能为空")));
  assert.ok(errors.some((error) => error.includes("username 不能为空")));
  assert.ok(errors.some((error) => error.includes("remoteRoot 不能为空")));
});

test("根目录必须是绝对路径", () => {
  const config = workspaceConfig();
  config.workspaces[0].remoteRoot = "srv/rikkahub";
  assert.ok(validate(config).some((error) => error.includes("绝对路径")));
});

test("私钥认证却没给私钥会被拒绝", () => {
  const config = workspaceConfig();
  config.workspaces[0].authType = "private_key";
  assert.ok(validate(config).some((error) => error.includes("privateKey")));
});

test("端口越界会被拒绝", () => {
  const config = workspaceConfig();
  config.workspaces[0].port = 70000;
  assert.ok(validate(config).some((error) => error.includes("port")));
});

test("sanitize 丢掉协议外的工作区字段，也不接受手填的远程目录", () => {
  const config = workspaceConfig();
  config.workspaces[0].remoteDir = "/tmp/别人的目录";
  config.workspaces[0].unknown = "x";
  const cleaned = sanitize(config);
  assert.equal(cleaned.workspaces[0].remoteDir, undefined);
  assert.equal(cleaned.workspaces[0].unknown, undefined);
  assert.equal(cleaned.workspaces[0].host, "10.0.0.5");
});

test("远程目录按识别码分：同一个根目录下不同用户拿到不同子目录", () => {
  const workspace = workspaceConfig().workspaces[0];
  assert.equal(resolveRemoteDir(workspace, "123456", "张三"), "/srv/rikkahub/123456");
  assert.equal(resolveRemoteDir(workspace, "654321", "李四"), "/srv/rikkahub/654321");
});

test("按用户名命名时目录带用户名，且路径可用", () => {
  const workspace = { ...workspaceConfig().workspaces[0], remoteDirNaming: "name" };
  assert.equal(resolveRemoteDir(workspace, "123456", "Zhang San"), "/srv/rikkahub/Zhang_San-123456");
  assert.equal(slugify("Zhang San"), "Zhang_San");
  // 名字全是中文时压不出可用字符，退回识别码，目录照样唯一
  assert.equal(resolveRemoteDir(workspace, "123456", "张三"), "/srv/rikkahub/123456");
});

test("下发时把最终目录写进配置，用户覆盖也改不了根目录", () => {
  const base = workspaceConfig();
  const config = applyUserOverrides(base, {
    overrides: { workspaces: { "dev-box": { username: "zhangsan", remoteRoot: "/tmp" } } },
  });
  assignWorkspaceDirs(config, "123456", "张三", base);
 assert.equal(config.workspaces[0].username, "zhangsan");
  assert.equal(config.workspaces[0].remoteDir, "/srv/rikkahub/123456");
  assert.equal(config.workspaces[0].remoteRoot, "/srv/rikkahub");
});

test("助手没指定工作区时默认用第一个启用的工作区", () => {
  const config = workspaceConfig();
  const cleaned = sanitize(config);
  assert.equal(cleaned.assistants[0].workspaceKey, "dev-box");
});

test("助手指定的工作区不存在时会被拒绝", () => {
  const config = workspaceConfig();
  config.assistants[0].workspaceKey = "不存在";
  assert.ok(validate(config).some((error) => error.includes("workspaceKey")));
});

test("助手可以指定用哪个工作区", () => {
  const config = workspaceConfig();
  config.workspaces.push({ ...config.workspaces[0], key: "other-box" });
  config.assistants[0].workspaceKey = "other-box";
  assert.deepEqual(validate(config), []);
  assert.equal(sanitize(config).assistants[0].workspaceKey, "other-box");
});

test("maskSensitiveConfig 对密钥、私钥与请求头值脱敏，且不修改原对象", () => {
  const src = workspaceConfig();
  src.providers[0].apiKey = "sk-1234567890abcdef";
  src.mcpServers[0].headers = [{ name: "Authorization", value: "Bearer secret-token-9999" }];
  src.workspaces[0].password = "super-secret-pass";
  src.workspaces[0].privateKey = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----";
  const masked = maskSensitiveConfig(src);
  assert.notEqual(masked.providers[0].apiKey, src.providers[0].apiKey);
  assert.ok(masked.providers[0].apiKey.includes("••••"));
  assert.notEqual(masked.mcpServers[0].headers[0].value, src.mcpServers[0].headers[0].value);
  assert.notEqual(masked.workspaces[0].password, src.workspaces[0].password);
  assert.ok(masked.workspaces[0].privateKey.includes("已脱敏"));
  // 原对象保持完整未改动
  assert.equal(src.providers[0].apiKey, "sk-1234567890abcdef");
});

test("buildEffectiveUserConfig 合并用户覆盖、分配远程目录、过滤启用技能并累加版本", () => {
  const base = workspaceConfig();
  base.version = 10;
  base.skills = [
    { name: "pdf", enabled: true, locked: true },
    { name: "draft", enabled: false, locked: true },
  ];
  const skillIndex = {
    pdf: { name: "pdf", sha256: "aaa111", size: 2048 },
    draft: { name: "draft", sha256: "bbb222", size: 512 },
  };
  const user = {
    name: "Alice",
    version: 3,
    codeExpiresAt: "2027-01-01T00:00:00.000Z",
    overrides: {
      mcpServers: { search: { headers: [{ name: "Authorization", value: "Bearer alice" }] } },
    },
  };
  const effective = buildEffectiveUserConfig(base, "292673", user, skillIndex);
  assert.equal(effective.version, 13);
  assert.equal(effective.mcpServers[0].headers[0].value, "Bearer alice");
  assert.equal(effective.workspaces[0].remoteDir, "/srv/rikkahub/292673");
  assert.equal(effective.skills.length, 1);
  assert.equal(effective.skills[0].name, "pdf");
  assert.equal(effective.skills[0].sha256, "aaa111");
  assert.equal(effective.codeExpiresAt, "2027-01-01T00:00:00.000Z");
});

test("toolHarness 默认开启，支持自定义下发并拦截非法阈值", () => {
  const cleanedDefault = sanitize(baseConfig());
  assert.deepEqual(cleanedDefault.toolHarness, {
    onDemandTools: true,
    onDemandThreshold: 8,
    codeMode: true,
    contextIndex: true,
    contextIndexThreshold: 16384,
    mcpToolIdleTimeoutSeconds: 120,
    mcpToolMaxTimeoutSeconds: 1800,
  });
  assert.deepEqual(validate(cleanedDefault), []);

  const custom = baseConfig();
  custom.toolHarness = { onDemandTools: true, onDemandThreshold: 0, codeMode: false };
  const cleanedCustom = sanitize(custom);
  assert.deepEqual(cleanedCustom.toolHarness, {
    onDemandTools: true,
    onDemandThreshold: 0,
    codeMode: false,
    contextIndex: true,
    contextIndexThreshold: 16384,
    mcpToolIdleTimeoutSeconds: 120,
    mcpToolMaxTimeoutSeconds: 1800,
  });
  assert.deepEqual(validate(cleanedCustom), []);

  const invalid = baseConfig();
  invalid.toolHarness = { onDemandTools: true, onDemandThreshold: -1, codeMode: true };
  assert.ok(validate(invalid).some((error) => error.includes("onDemandThreshold")));

  // 超过上限（避免客户端 Int 溢出）必须被拒绝
  const overflow = baseConfig();
  overflow.toolHarness = { onDemandTools: true, onDemandThreshold: 100000000000, codeMode: true };
  assert.ok(validate(sanitize(overflow)).some((error) => error.includes("onDemandThreshold")));

  // 字符串 "false" 不得被静默转成 true，应被 validate 拦截
  const badBool = baseConfig();
  badBool.toolHarness = { onDemandTools: "false", onDemandThreshold: 8, codeMode: "false" };
  const badBoolErrors = validate(sanitize(badBool));
  assert.ok(badBoolErrors.some((error) => error.includes("onDemandTools")));
  assert.ok(badBoolErrors.some((error) => error.includes("codeMode")));

  // 大输出索引：可关闭、可改阈值，阈值超出范围或类型不对时拦截
  const indexOff = baseConfig();
  indexOff.toolHarness = { contextIndex: false, contextIndexThreshold: 8192 };
  const cleanedIndexOff = sanitize(indexOff);
  assert.equal(cleanedIndexOff.toolHarness.contextIndex, false);
  assert.equal(cleanedIndexOff.toolHarness.contextIndexThreshold, 8192);
  assert.deepEqual(validate(cleanedIndexOff), []);

  for (const bad of [1024, 300000, 4096.5, "16384"]) {
    const badThreshold = baseConfig();
    badThreshold.toolHarness = { contextIndexThreshold: bad };
    assert.ok(
      validate(sanitize(badThreshold)).some((error) => error.includes("contextIndexThreshold")),
      `阈值 ${bad} 应被拦截`,
    );
  }
  const badIndexBool = baseConfig();
  badIndexBool.toolHarness = { contextIndex: "false" };
  assert.ok(validate(sanitize(badIndexBool)).some((error) => error.includes("contextIndex")));
});

test("toolHarness 下发 MCP 工具调用超时，拦截越界和总上限小于空闲超时", () => {
  const custom = baseConfig();
  custom.toolHarness = { mcpToolIdleTimeoutSeconds: 300, mcpToolMaxTimeoutSeconds: 7200 };
  const cleaned = sanitize(custom);
  assert.equal(cleaned.toolHarness.mcpToolIdleTimeoutSeconds, 300);
  assert.equal(cleaned.toolHarness.mcpToolMaxTimeoutSeconds, 7200);
  assert.deepEqual(validate(cleaned), []);

  for (const bad of [5, 4000, 30.5, "120"]) {
    const config = baseConfig();
    config.toolHarness = { mcpToolIdleTimeoutSeconds: bad };
    assert.ok(
      validate(sanitize(config)).some((error) => error.includes("mcpToolIdleTimeoutSeconds")),
      `空闲超时 ${bad} 应被拦截`,
    );
  }
  for (const bad of [5, 100000, "1800"]) {
    const config = baseConfig();
    config.toolHarness = { mcpToolMaxTimeoutSeconds: bad };
    assert.ok(
      validate(sanitize(config)).some((error) => error.includes("mcpToolMaxTimeoutSeconds")),
      `总上限 ${bad} 应被拦截`,
    );
  }
  const inverted = baseConfig();
  inverted.toolHarness = { mcpToolIdleTimeoutSeconds: 600, mcpToolMaxTimeoutSeconds: 300 };
  assert.ok(validate(sanitize(inverted)).some((error) => error.includes("不能小于")));
});

// 地址里混进空白是复制粘贴时最常见的脏数据：空白会被编码成 %20 发出去，
// ?key=xxx 这类参数直接失效，服务端表现为「连接正常，但一个工具都没有」
test("MCP 地址里的空白字符会被去掉", () => {
  assert.equal(
    normalizeMcpUrl("https://mcp.amap.com/mcp?key= 189d03b5d89c14948ed35025b29214f2"),
    "https://mcp.amap.com/mcp?key=189d03b5d89c14948ed35025b29214f2",
  );
  assert.equal(normalizeMcpUrl("  https://example.com/mcp \n"), "https://example.com/mcp");
  assert.equal(normalizeMcpUrl(undefined), "");
});

test("sanitize 会顺手清掉 MCP 地址里的空白", () => {
  const config = baseConfig();
  config.mcpServers[0].url = "https://mcp.example.com/mcp?key= abc";
  const cleaned = sanitize(config);
  assert.equal(cleaned.mcpServers[0].url, "https://mcp.example.com/mcp?key=abc");
});

test("normalizeMcpServers 只动 url 字段", () => {
  const servers = normalizeMcpServers([
    { key: "a", url: "https://a.example.com/mcp?k= 1", name: "A" },
    { key: "b" },
  ]);
  assert.equal(servers[0].url, "https://a.example.com/mcp?k=1");
  assert.equal(servers[0].name, "A");
  assert.deepEqual(servers[1], { key: "b" });
});

test("管理页登录连续输错达到阈值后会触发 IP 临时封禁，且跨 IP 累计达到全局上限会触发全局冷却", () => {
  resetAdminAuthFailures();
  const ip = "admin-test-ip";
  const t0 = Date.parse("2026-01-01T00:00:00.000Z");
  assert.equal(isAdminRateLimited(ip, t0), false);
  for (let i = 0; i < MAX_ADMIN_FAILS_PER_WINDOW - 1; i++) {
    assert.equal(chargeAdminAuthFailure(ip, t0), true);
    assert.equal(isAdminRateLimited(ip, t0), false);
  }
  // 第 MAX_ADMIN_FAILS_PER_WINDOW 次触发单 IP 封禁
  assert.equal(chargeAdminAuthFailure(ip, t0), false);
  assert.equal(isAdminRateLimited(ip, t0), true);
  // 别的 IP 暂不受影响
  assert.equal(isAdminRateLimited("admin-other-ip", t0), false);
  // 清除后恢复正常
  clearAdminAuthFailure(ip);
  assert.equal(isAdminRateLimited(ip, t0), false);

  // 多 IP 分布式暴力枚举达到全局上限后，全新 IP 也会被统一冷却拦截
  resetAdminAuthFailures();
  for (let i = 0; i < MAX_GLOBAL_ADMIN_FAILS_PER_WINDOW - 1; i++) {
    assert.equal(chargeAdminAuthFailure(`dist-ip-${i}`, t0), true);
  }
  assert.equal(chargeAdminAuthFailure("dist-ip-last", t0), false);
  assert.equal(isAdminRateLimited("clean-ip-never-seen", t0), true);
  resetAdminAuthFailures();
});

// 放在最后：会把全局失败预算打满
test("全局预算耗尽后不再放行新的无效尝试", () => {
  // 把预算用光（前面的用例已经消耗了一部分，多刷几次确保见底）
  for (let i = 0; i < MAX_GLOBAL_FAILS_PER_HOUR + 10; i++) chargeInvalidAttempt(`flood-${i}`);
  // 预算用完了，换个干净的来源也不行
  assert.equal(chargeInvalidAttempt("never-seen-ip"), false);
});
