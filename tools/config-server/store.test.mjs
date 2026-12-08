// 用户表、配置文件损坏时的写入保护：node --test tools/config-server/
// 路径在模块加载时就定死了，所以先设环境变量再动态 import

import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import test from "node:test";

const dir = await fs.mkdtemp(path.join(os.tmpdir(), "rikkahub-config-store-"));
const usersPath = path.join(dir, "users.json");
const configPath = path.join(dir, "rikkahub.json");
process.env.USERS = usersPath;
process.env.CONFIG = configPath;
process.env.SKILLS_DIR = path.join(dir, "skills");

const corruptUsers = '{"123456": {"name": "张三",}}\n';
const corruptConfig = '{"version": 3, "providers": [}\n';
await fs.writeFile(usersPath, corruptUsers);
await fs.writeFile(configPath, corruptConfig);

const { readUsers, updateConfigSerialized, updateUsersSerialized } = await import("./server.mjs");

test.after(async () => {
  await fs.rm(dir, { recursive: true, force: true });
});

test("用户文件损坏且没有上一份时，只读退回空表、不抛错", async () => {
  assert.deepEqual(await readUsers(), {});
});

test("用户文件损坏且没有上一份时拒绝写入，原文件保持不动", async () => {
  await assert.rejects(
    updateUsersSerialized((users) => {
      users["654321"] = { name: "新用户" };
    }),
    /拒绝写入/,
  );
  assert.equal(await fs.readFile(usersPath, "utf8"), corruptUsers);
});

test("修好文件后可以正常写入", async () => {
  await fs.writeFile(usersPath, '{"123456": {"name": "张三"}}\n');
  await updateUsersSerialized((users) => {
    users["654321"] = { name: "新用户" };
  });
  const saved = JSON.parse(await fs.readFile(usersPath, "utf8"));
  assert.deepEqual(Object.keys(saved).sort(), ["123456", "654321"]);
});

test("配置文件损坏且没有上一份时，配置写入链拒绝写入，原文件保持不动", async () => {
  await assert.rejects(
    updateConfigSerialized((current) => {
      current.version += 1;
      return true;
    }),
    /拒绝写入/,
  );
  assert.equal(await fs.readFile(configPath, "utf8"), corruptConfig);
});
