// 服务端技能库模块的纯函数与磁盘存储自检：node --test tools/config-server/

import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import zlib from "node:zlib";

import {
  buildDeterministicZip,
  createSkillStore,
  discoverSkillsFromFiles,
  extractTarGz,
  extractZip,
  normalizeRelativePath,
  parseGitHubUrl,
  parseSkillFrontmatter,
  sha256Hex,
  validateSkillMarkdown,
  validateSkillName,
} from "./skills.mjs";
import { enrichConfigSkills, sanitize, validate } from "./server.mjs";

/** 构造标准 USTAR tar.gz 供测试用 */
function makeTarGz(entries) {
  const blocks = [];
  for (const [rawPath, content] of entries) {
    const data = Buffer.isBuffer(content) ? content : Buffer.from(content, "utf8");
    const header = Buffer.alloc(512);
    header.write(rawPath, 0, Math.min(rawPath.length, 100), "utf8");
    header.write("0000644\0", 100, 8, "ascii");
    header.write("0000000\0", 108, 8, "ascii");
    header.write("0000000\0", 116, 8, "ascii");
    header.write(`${data.length.toString(8).padStart(11, "0")}\0`, 124, 12, "ascii");
    header.write("00000000000\0", 136, 12, "ascii");
    header.write("        ", 148, 8, "ascii");
    header[156] = "0".charCodeAt(0);
    header.write("ustar\0", 257, 6, "ascii");
    header.write("00", 263, 2, "ascii");
    let sum = 0;
    for (let i = 0; i < 512; i++) sum += header[i];
    header.write(`${sum.toString(8).padStart(6, "0")}\0 `, 148, 8, "ascii");
    blocks.push(header);
    if (data.length > 0) {
      blocks.push(data);
      const pad = (512 - (data.length % 512)) % 512;
      if (pad > 0) blocks.push(Buffer.alloc(pad));
    }
  }
  blocks.push(Buffer.alloc(1024));
  return zlib.gzipSync(Buffer.concat(blocks));
}

test("parseGitHubUrl 支持仓库、分支子目录、blob 与简写，并拦截非 GitHub 域名防 SSRF", () => {
  assert.deepEqual(parseGitHubUrl("https://github.com/anthropics/skills"), {
    owner: "anthropics",
    repo: "skills",
    ref: "HEAD",
    subpath: "",
    canonicalUrl: "https://github.com/anthropics/skills",
  });
  assert.deepEqual(parseGitHubUrl("anthropics/skills"), {
    owner: "anthropics",
    repo: "skills",
    ref: "HEAD",
    subpath: "",
    canonicalUrl: "https://github.com/anthropics/skills",
  });
  assert.deepEqual(parseGitHubUrl("https://github.com/anthropics/skills/tree/main/skills/pdf"), {
    owner: "anthropics",
    repo: "skills",
    ref: "main",
    subpath: "skills/pdf",
    canonicalUrl: "https://github.com/anthropics/skills/tree/main/skills/pdf",
  });
  assert.deepEqual(
    parseGitHubUrl("https://github.com/anthropics/skills/blob/main/skills/pdf/SKILL.md"),
    {
      owner: "anthropics",
      repo: "skills",
      ref: "main",
      subpath: "skills/pdf",
      canonicalUrl: "https://github.com/anthropics/skills/tree/main/skills/pdf",
    },
  );
  // SSRF 防护：非 github.com 域名一律拒绝
  assert.equal(parseGitHubUrl("http://127.0.0.1:8080/a/b"), null);
  assert.equal(parseGitHubUrl("https://evil.example.com/anthropics/skills"), null);
  assert.equal(parseGitHubUrl("file:///etc/passwd"), null);
});

test("parseSkillFrontmatter 支持普通值、引号与多行折叠块", () => {
  const md = `---
name: "pdf"
description: >
  Comprehensive PDF toolkit
  for reading and merging files.
compatibility: 'Requires python3'
---

# PDF Skill
`;
  const fm = parseSkillFrontmatter(md);
  assert.equal(fm.name, "pdf");
  assert.equal(fm.description, "Comprehensive PDF toolkit for reading and merging files.");
  assert.equal(fm.compatibility, "Requires python3");
  assert.equal(validateSkillMarkdown(md).ok, true);
});

test("validateSkillName 与客户端 SkillValidator 规则保持一致", () => {
  assert.equal(validateSkillName("pdf"), null);
  assert.equal(validateSkillName("frontend-design"), null);
  assert.notEqual(validateSkillName(""), null);
  assert.notEqual(validateSkillName(" leading"), null);
  assert.notEqual(validateSkillName(".hidden"), null);
  assert.notEqual(validateSkillName("a/b"), null);
  assert.notEqual(validateSkillName("a\\b"), null);
  assert.notEqual(validateSkillName("a".repeat(65)), null);
});

test("normalizeRelativePath 拦截路径穿越", () => {
  assert.equal(normalizeRelativePath("scripts/run.py"), "scripts/run.py");
  assert.equal(normalizeRelativePath("../evil.txt"), null);
  assert.equal(normalizeRelativePath("a/../../evil.txt"), null);
});

test("buildDeterministicZip 与 extractZip 往返一致且 sha256 确定", () => {
  const filesA = new Map([
    ["SKILL.md", Buffer.from("---\nname: demo\ndescription: hi\n---\nbody")],
    ["scripts/run.py", Buffer.from("print('ok')\n")],
    ["assets/bin.dat", Buffer.from([0, 1, 2, 255, 128])],
  ]);
  const filesB = new Map([...filesA.entries()].reverse());
  const zipA = buildDeterministicZip(filesA);
  const zipB = buildDeterministicZip(filesB);
  assert.equal(sha256Hex(zipA), sha256Hex(zipB));

  const unpacked = extractZip(zipA);
  assert.equal(unpacked.size, 3);
  assert.deepEqual(unpacked.get("assets/bin.dat"), Buffer.from([0, 1, 2, 255, 128]));
  assert.equal(unpacked.get("scripts/run.py").toString("utf8"), "print('ok')\n");
});

test("extractTarGz + discoverSkillsFromFiles 可从多技能仓库识别全部技能", () => {
  const tarGz = makeTarGz([
    ["skills-main/README.md", "# Skills repo"],
    ["skills-main/skills/pdf/SKILL.md", "---\nname: pdf\ndescription: PDF tools\n---\nUse pdf"],
    ["skills-main/skills/pdf/scripts/merge.py", "print('merge')"],
    ["skills-main/skills/docx/SKILL.md", "---\nname: docx\ndescription: Word tools\n---\nUse docx"],
    ["skills-main/skills/broken/SKILL.md", "---\nname: broken\n---\nNo desc"],
  ]);
  const files = extractTarGz(tarGz, { stripComponents: 1 });
  const discovered = discoverSkillsFromFiles(files);
  assert.equal(discovered.length, 3);

  const byName = new Map(discovered.map((item) => [item.name, item]));
  assert.equal(byName.get("pdf").valid, true);
  assert.equal(byName.get("pdf").fileCount, 2);
  assert.equal(byName.get("pdf").files.has("scripts/merge.py"), true);
  assert.equal(byName.get("docx").valid, true);
  assert.equal(byName.get("broken").valid, false);
  assert.ok(byName.get("broken").error.includes("description"));
});

test("createSkillStore 安装、读取包、预览与删除工作正常", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "rikkahub-skills-test-"));
  try {
    const store = createSkillStore(tmpDir);
    const files = new Map([
      ["SKILL.md", Buffer.from("---\nname: pdf\ndescription: PDF tools\n---\nHello")],
      ["references/guide.md", Buffer.from("# Guide")],
    ]);
    const entry = await store.installSkill({
      name: "pdf",
      description: "PDF tools",
      files,
      source: { type: "github", owner: "anthropics", repo: "skills", ref: "HEAD", subpath: "skills/pdf" },
    });
    assert.equal(entry.name, "pdf");
    assert.equal(entry.fileCount, 2);
    assert.equal(entry.sha256.length, 64);

    const bundle = await store.readSkillBundle("pdf");
    assert.ok(bundle);
    assert.equal(sha256Hex(bundle.buffer), entry.sha256);

    const preview = await store.readSkillPreview("pdf");
    assert.ok(preview.content.includes("Hello"));
    assert.deepEqual(preview.files, ["SKILL.md", "references/guide.md"]);

    assert.equal(await store.removeSkill("pdf"), true);
    assert.equal(await store.getSkill("pdf"), null);
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("syncPublishedSkills 只向 published/ 暴露已勾选下发的技能，且收紧私有目录权限", async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "rikkahub-skills-pub-"));
  try {
    const store = createSkillStore(tmpDir);
    await store.installSkill({
      name: "pdf",
      description: "PDF",
      files: new Map([
        ["SKILL.md", Buffer.from("---\nname: pdf\ndescription: PDF\n---\nbody")],
        ["scripts/run.sh", Buffer.from("#!/bin/sh\necho hi\n")],
      ]),
    });
    await store.installSkill({
      name: "secret-unselected",
      description: "Not distributed",
      files: new Map([
        ["SKILL.md", Buffer.from("---\nname: secret-unselected\ndescription: hidden\n---\nhidden")],
      ]),
    });

    // 只发布 pdf
    const published1 = await store.syncPublishedSkills(["pdf"]);
    assert.deepEqual(published1, ["pdf"]);
    const entries1 = await fs.readdir(store.publishedRoot);
    assert.deepEqual(entries1, ["pdf"]);

    // 校验目录权限：files/ 为 0700 私有，published/ 为 0755 只读公开
    const filesStat = await fs.stat(path.join(tmpDir, "files"));
    const pubStat = await fs.stat(store.publishedRoot);
    assert.equal(filesStat.mode & 0o777, 0o700);
    assert.equal(pubStat.mode & 0o777, 0o755);

    // 取消下发后自动从 published/ 清除
    const published2 = await store.syncPublishedSkills([]);
    assert.deepEqual(published2, []);
    const entries2 = await fs.readdir(store.publishedRoot);
    assert.deepEqual(entries2, []);
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test("config.skills 校验、裁剪与元数据补全", () => {
  const cleaned = sanitize({
    schemaVersion: 1,
    version: 1,
    skills: [{ name: "pdf", locked: true, enabled: true, extra: "drop" }],
  });
  assert.equal(cleaned.skills.length, 1);
  assert.equal(cleaned.skills[0].extra, undefined);
  assert.deepEqual(validate(cleaned), []);

  const bad = sanitize({
    schemaVersion: 1,
    version: 1,
    skills: [{ name: "a/b" }],
  });
  assert.ok(validate(bad).some((err) => err.includes("skills[0].name")));

  const index = { pdf: { name: "pdf", sha256: "abc123", size: 512 } };
  const enriched = enrichConfigSkills(cleaned.skills, index, { requireInstalled: true });
  assert.deepEqual(enriched.errors, []);
  assert.equal(enriched.skills[0].sha256, "abc123");
  assert.equal(enriched.skills[0].downloadPath, "/skills/pdf.zip");

  const missing = enrichConfigSkills([{ name: "ghost", enabled: true }], index, {
    requireInstalled: true,
  });
  assert.ok(missing.errors.some((err) => err.includes("未安装的技能")));
});
