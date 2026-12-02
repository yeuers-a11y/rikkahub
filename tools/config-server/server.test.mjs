// 远程配置后台的纯函数自检：node --test tools/config-server/
//
// 覆盖三处最容易改坏、又最不容易在界面上看出来的逻辑：
// 配置校验、按用户合并覆盖、识别码试错限流。

import assert from "node:assert/strict";
import test from "node:test";

import {
  applyUserOverrides,
  CODE_HARD_MAX_DAYS,
  CODE_TTL_DAYS,
  codeState,
  forwardedIp,
  generateUserCode,
  KEY_PATTERN,
  MAX_GLOBAL_FAILS_PER_HOUR,
  chargeInvalidAttempt,
  sanitize,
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

test("引用断裂的助手会被拒绝", () => {
  const config = baseConfig();
  config.assistants[0].modelKey = "不存在";
  assert.ok(validate(config).some((error) => error.includes("模型")));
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

// 放在最后：会把全局失败预算打满
test("全局预算耗尽后不再放行新的无效尝试", () => {
  // 把预算用光（前面的用例已经消耗了一部分，多刷几次确保见底）
  for (let i = 0; i < MAX_GLOBAL_FAILS_PER_HOUR + 10; i++) chargeInvalidAttempt(`flood-${i}`);
  // 预算用完了，换个干净的来源也不行
  assert.equal(chargeInvalidAttempt("never-seen-ip"), false);
});
