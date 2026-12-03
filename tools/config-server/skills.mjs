// 服务端技能库管理：
// - 支持从 GitHub 仓库（含单仓库多技能，如 https://github.com/anthropics/skills）或本地 .zip / SKILL.md 导入
// - 纯 Node 内置模块实现（零第三方依赖）：内置 tar.gz 解包、zip 读写、frontmatter 校验
// - 校验规则与客户端 SkillValidator.kt 保持一致，避免服务端能导入但客户端拒收

import crypto from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";
import zlib from "node:zlib";

export const MAX_SKILL_NAME_LENGTH = 64;
export const MAX_ARCHIVE_BYTES = 50 * 1024 * 1024; // 单个导入归档最大 50MB
export const MAX_SKILL_BYTES = 10 * 1024 * 1024; // 单个技能展开后最大 10MB
export const MAX_SKILL_FILES = 300; // 单个技能最多文件数
const MAX_ARCHIVE_ENTRIES = 10000;

/** 与客户端 SkillValidator.kt 对齐的 frontmatter 解析 */
export function parseSkillFrontmatter(content) {
  const text = String(content ?? "").replace(/^\uFEFF/, "");
  if (!text.startsWith("---")) return {};
  const match = text.slice(3).match(/\r?\n---(?:\r?\n|$)/);
  if (!match) return {};
  const yamlBlock = text.slice(3, 3 + match.index).replace(/^\r?\n/, "");
  if (!yamlBlock.trim()) return {};

  const result = {};
  const lines = yamlBlock.split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (!line.trim() || /^\s*#/.test(line)) continue;
    // 只处理顶层 key: value，缩进行归属上一个块值或嵌套结构
    const kv = line.match(/^([A-Za-z0-9_-]+)\s*:\s*(.*)$/);
    if (!kv) continue;
    const key = kv[1];
    const raw = kv[2].trim();

    if (raw === "|" || raw === "|-" || raw === ">" || raw === ">-") {
      const folded = raw.startsWith(">");
      const blockLines = [];
      let baseIndent = null;
      while (i + 1 < lines.length) {
        const next = lines[i + 1];
        if (!next.trim()) {
          blockLines.push("");
          i++;
          continue;
        }
        const indentMatch = next.match(/^(\s+)/);
        if (!indentMatch) break;
        const indent = indentMatch[1].length;
        if (baseIndent === null) baseIndent = indent;
        if (indent < baseIndent) break;
        blockLines.push(next.slice(baseIndent));
        i++;
      }
      // 去掉末尾空行
      while (blockLines.length > 0 && blockLines[blockLines.length - 1] === "") {
        blockLines.pop();
      }
      if (folded) {
        result[key] = blockLines.reduce((acc, cur, idx) => {
          if (idx === 0) return cur;
          if (cur === "" || blockLines[idx - 1] === "") return `${acc}\n${cur}`;
          return `${acc} ${cur}`;
        }, "");
      } else {
        result[key] = blockLines.join("\n");
      }
    } else if (raw === "") {
      // 可能是多行缩进标量或嵌套 map/list，忽略非字符串结构
      continue;
    } else {
      result[key] = unquoteYamlScalar(raw);
    }
  }
  return result;
}

function unquoteYamlScalar(value) {
  if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
    try {
      return JSON.parse(value);
    } catch {
      return value.slice(1, -1);
    }
  }
  if (value.length >= 2 && value.startsWith("'") && value.endsWith("'")) {
    return value.slice(1, -1).replace(/''/g, "'");
  }
  return value;
}

/**
 * 校验技能名（与客户端 SkillValidator.kt 保持 1:1 一致）。
 * 返回 null 表示合法，否则返回中文错误原因。
 */
export function validateSkillName(name) {
  if (typeof name !== "string" || !name.trim()) return "缺少 name";
  if (name !== name.trim()) return "name 首尾不能包含空白字符";
  if (name.length > MAX_SKILL_NAME_LENGTH) return `name 长度不能超过 ${MAX_SKILL_NAME_LENGTH} 个字符`;
  if (name.startsWith(".")) return "name 不能以 . 开头";
  for (const ch of name) {
    const code = ch.charCodeAt(0);
    if (ch === "/" || ch === "\\" || code <= 0x1f || (code >= 0x7f && code <= 0x9f)) {
      return "name 不能包含斜杠或控制字符";
    }
  }
  return null;
}

/** 校验 SKILL.md 内容，成功返回 { ok: true, name, description, compatibility } */
export function validateSkillMarkdown(content) {
  const fm = parseSkillFrontmatter(content);
  const nameError = validateSkillName(fm.name);
  if (nameError) return { ok: false, error: nameError };
  const description = typeof fm.description === "string" ? fm.description.trim() : "";
  if (!description) return { ok: false, error: "缺少 description" };
  return {
    ok: true,
    name: fm.name,
    description,
    compatibility: typeof fm.compatibility === "string" ? fm.compatibility.trim() : undefined,
  };
}

/**
 * 解析 GitHub 链接，只放行 github.com（防止内网服务端被当 SSRF 跳板）。
 * 支持：
 * - https://github.com/owner/repo
 * - https://github.com/owner/repo.git
 * - https://github.com/owner/repo/tree/branch
 * - https://github.com/owner/repo/tree/branch/sub/path
 * - https://github.com/owner/repo/blob/branch/sub/path/SKILL.md
 * - owner/repo
 */
export function parseGitHubUrl(input) {
  const raw = String(input ?? "").trim();
  if (!raw) return null;

  // 允许 owner/repo 简写（如 anthropics/skills）
  const shortMatch = raw.match(/^([A-Za-z0-9_.-]+)\/([A-Za-z0-9_.-]+?)(?:\.git)?$/);
  if (shortMatch) {
    const [, owner, repo] = shortMatch;
    return {
      owner,
      repo,
      ref: "HEAD",
      subpath: "",
      canonicalUrl: `https://github.com/${owner}/${repo}`,
    };
  }

  let parsed;
  try {
    parsed = new URL(raw);
  } catch {
    return null;
  }
  if (parsed.protocol !== "https:" && parsed.protocol !== "http:") return null;
  if (parsed.hostname.toLowerCase() !== "github.com") return null;

  const segments = parsed.pathname.split("/").filter(Boolean);
  if (segments.length < 2) return null;
  const owner = segments[0];
  const repo = segments[1].replace(/\.git$/i, "");
  if (!/^[A-Za-z0-9_.-]+$/.test(owner) || !/^[A-Za-z0-9_.-]+$/.test(repo)) return null;

  let ref = "HEAD";
  let subpath = "";
  if (segments.length >= 4 && (segments[2] === "tree" || segments[2] === "blob")) {
    ref = decodeURIComponent(segments[3]);
    const rest = segments.slice(4).map((s) => decodeURIComponent(s));
    if (segments[2] === "blob" && rest.length > 0 && rest[rest.length - 1].toLowerCase() === "skill.md") {
      rest.pop();
    }
    subpath = rest.join("/");
  }

  const canonicalUrl = subpath
    ? `https://github.com/${owner}/${repo}/tree/${encodeURIComponent(ref)}/${subpath}`
    : ref !== "HEAD"
      ? `https://github.com/${owner}/${repo}/tree/${encodeURIComponent(ref)}`
      : `https://github.com/${owner}/${repo}`;

  return { owner, repo, ref, subpath, canonicalUrl };
}

/** 归一化归档内路径，拦截 .. 与绝对路径（防路径穿越） */
export function normalizeRelativePath(rawPath) {
  const parts = String(rawPath ?? "")
    .replace(/\\/g, "/")
    .split("/")
    .filter((part) => part && part !== ".");
  if (parts.length === 0 || parts.some((part) => part === "..")) return null;
  return parts.join("/");
}

/**
 * 解析 .tar.gz Buffer，返回 Map<relativePath, Buffer>。
 * 纯 Node 内置 zlib 实现，忽略软链接与特殊设备文件，支持 USTAR prefix / PAX path / GNU LongLink。
 */
export function extractTarGz(gzBuffer, { stripComponents = 0, maxBytes = MAX_ARCHIVE_BYTES } = {}) {
  const tar = zlib.gunzipSync(gzBuffer, { maxOutputLength: maxBytes });
  const files = new Map();
  let offset = 0;
  let totalBytes = 0;
  let entryCount = 0;
  let pendingPaxPath = null;
  let pendingGnuLongName = null;

  while (offset + 512 <= tar.length) {
    const header = tar.subarray(offset, offset + 512);
    offset += 512;

    // 连续全 0 块表示归档结束
    let allZero = true;
    for (let i = 0; i < 512; i++) {
      if (header[i] !== 0) {
        allZero = false;
        break;
      }
    }
    if (allZero) break;

    entryCount += 1;
    if (entryCount > MAX_ARCHIVE_ENTRIES) {
      throw new Error("归档文件数量超过上限");
    }

    const nameField = readCString(header, 0, 100);
    const sizeOctal = readCString(header, 124, 12).trim();
    const size = sizeOctal ? parseInt(sizeOctal, 8) : 0;
    if (!Number.isFinite(size) || size < 0) {
      throw new Error("归档包含损坏的文件长度");
    }
    const typeFlag = String.fromCharCode(header[156]);
    const prefix = readCString(header, 345, 155);

    const dataEnd = offset + size;
    if (dataEnd > tar.length) {
      throw new Error("归档数据被截断");
    }
    const data = tar.subarray(offset, dataEnd);
    const paddedSize = Math.ceil(size / 512) * 512;
    offset += paddedSize;

    // PAX 扩展头（GitHub 归档里超长路径走这里）
    if (typeFlag === "x" || typeFlag === "g") {
      if (typeFlag === "x") {
        pendingPaxPath = parsePaxPath(data.toString("utf8"));
      }
      continue;
    }
    // GNU LongLink
    if (typeFlag === "L") {
      pendingGnuLongName = data.toString("utf8").replace(/\0+$/, "");
      continue;
    }

    let rawName = pendingPaxPath ?? pendingGnuLongName ?? (prefix ? `${prefix}/${nameField}` : nameField);
    pendingPaxPath = null;
    pendingGnuLongName = null;

    // 只收普通文件，跳过目录、软链接、硬链接等
    if (typeFlag !== "0" && typeFlag !== "\0") continue;

    if (stripComponents > 0) {
      const stripped = rawName.replace(/^\/+/, "").split("/").slice(stripComponents).join("/");
      rawName = stripped;
    }
    const cleanPath = normalizeRelativePath(rawName);
    if (!cleanPath) continue;

    totalBytes += size;
    if (totalBytes > maxBytes) {
      throw new Error("归档解压后总大小超过限制");
    }
    // 拷贝一份独立 Buffer，避免整块 tar buffer 无法回收
    files.set(cleanPath, Buffer.from(data));
  }

  return files;
}

function readCString(buf, start, length) {
  let end = start;
  const limit = start + length;
  while (end < limit && buf[end] !== 0) end++;
  return buf.subarray(start, end).toString("utf8");
}

function parsePaxPath(text) {
  let idx = 0;
  while (idx < text.length) {
    const space = text.indexOf(" ", idx);
    if (space < 0) break;
    const len = parseInt(text.slice(idx, space), 10);
    if (!Number.isFinite(len) || len <= 0) break;
    const record = text.slice(space + 1, idx + len).replace(/\n$/, "");
    const eq = record.indexOf("=");
    if (eq > 0 && record.slice(0, eq) === "path") {
      return record.slice(eq + 1);
    }
    idx += len;
  }
  return null;
}

/**
 * 解析 .zip Buffer（支持 STORE 与 DEFLATE），返回 Map<relativePath, Buffer>。
 * 优先按 End of Central Directory 读取（支持 data descriptor 流式生成的 zip）。
 */
export function extractZip(zipBuffer, { maxBytes = MAX_ARCHIVE_BYTES } = {}) {
  if (!Buffer.isBuffer(zipBuffer) || zipBuffer.length < 22) {
    throw new Error("不是有效的 ZIP 文件");
  }
  // 从末尾反向找 EOCD 签名 0x06054b50
  const minOffset = Math.max(0, zipBuffer.length - 65557);
  let eocdOffset = -1;
  for (let i = zipBuffer.length - 22; i >= minOffset; i--) {
    if (zipBuffer.readUInt32LE(i) === 0x06054b50) {
      eocdOffset = i;
      break;
    }
  }
  if (eocdOffset < 0) throw new Error("ZIP 缺少目录结尾记录");

  const entryCount = zipBuffer.readUInt16LE(eocdOffset + 10);
  const cdSize = zipBuffer.readUInt32LE(eocdOffset + 12);
  const cdOffset = zipBuffer.readUInt32LE(eocdOffset + 16);
  if (entryCount > MAX_ARCHIVE_ENTRIES) throw new Error("ZIP 文件数量超过上限");
  if (cdOffset + cdSize > zipBuffer.length) throw new Error("ZIP 中央目录损坏");

  const files = new Map();
  let cursor = cdOffset;
  let totalBytes = 0;

  for (let i = 0; i < entryCount; i++) {
    if (cursor + 46 > zipBuffer.length || zipBuffer.readUInt32LE(cursor) !== 0x02014b50) {
      throw new Error("ZIP 目录项损坏");
    }
    const method = zipBuffer.readUInt16LE(cursor + 10);
    const compressedSize = zipBuffer.readUInt32LE(cursor + 20);
    const uncompressedSize = zipBuffer.readUInt32LE(cursor + 24);
    const nameLen = zipBuffer.readUInt16LE(cursor + 28);
    const extraLen = zipBuffer.readUInt16LE(cursor + 30);
    const commentLen = zipBuffer.readUInt16LE(cursor + 32);
    const externalAttr = zipBuffer.readUInt32LE(cursor + 38);
    const localHeaderOffset = zipBuffer.readUInt32LE(cursor + 42);

    const rawName = zipBuffer.subarray(cursor + 46, cursor + 46 + nameLen).toString("utf8");
    cursor += 46 + nameLen + extraLen + commentLen;

    // 跳过目录和 Unix symlink (0o120000)
    const unixMode = (externalAttr >>> 16) & 0o170000;
    if (rawName.endsWith("/") || unixMode === 0o120000) continue;

    const cleanPath = normalizeRelativePath(rawName);
    if (!cleanPath) continue;

    if (localHeaderOffset + 30 > zipBuffer.length || zipBuffer.readUInt32LE(localHeaderOffset) !== 0x04034b50) {
      throw new Error("ZIP 本地文件头损坏");
    }
    const localNameLen = zipBuffer.readUInt16LE(localHeaderOffset + 26);
    const localExtraLen = zipBuffer.readUInt16LE(localHeaderOffset + 28);
    const dataStart = localHeaderOffset + 30 + localNameLen + localExtraLen;
    const dataEnd = dataStart + compressedSize;
    if (dataEnd > zipBuffer.length) throw new Error("ZIP 数据区越界");

    const compressed = zipBuffer.subarray(dataStart, dataEnd);
    let content;
    if (method === 0) {
      content = Buffer.from(compressed);
    } else if (method === 8) {
      content = zlib.inflateRawSync(compressed, { maxOutputLength: maxBytes - totalBytes });
    } else {
      throw new Error(`不支持的 ZIP 压缩方式：${method}`);
    }

    if (uncompressedSize > 0 && content.length !== uncompressedSize) {
      throw new Error(`ZIP 文件长度校验失败：${cleanPath}`);
    }
    totalBytes += content.length;
    if (totalBytes > maxBytes) throw new Error("ZIP 解压后总大小超过限制");
    files.set(cleanPath, content);
  }

  return files;
}

// 预计算标准 IEEE 802.3 CRC32 查找表
const CRC32_TABLE = new Uint32Array(256);
for (let i = 0; i < 256; i++) {
  let c = i;
  for (let k = 0; k < 8; k++) {
    c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
  }
  CRC32_TABLE[i] = c >>> 0;
}

function crc32(buffer) {
  let crc = 0xffffffff;
  for (let i = 0; i < buffer.length; i++) {
    crc = CRC32_TABLE[(crc ^ buffer[i]) & 0xff] ^ (crc >>> 8);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

/**
 * 确定性构建标准 ZIP（按路径排序 + 固定时间戳），相同文件集合永远产生相同的 sha256。
 * Android java.util.zip.ZipInputStream 可直接解压。
 */
export function buildDeterministicZip(filesMap) {
  const entries = [...filesMap.entries()]
    .map(([name, data]) => [name, Buffer.isBuffer(data) ? data : Buffer.from(data)])
    .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0));

  const localParts = [];
  const centralParts = [];
  let offset = 0;
  // 固定 DOS 时间：2026-01-01 00:00:00
  const dosTime = 0;
  const dosDate = ((2026 - 1980) << 9) | (1 << 5) | 1;
  const utf8Flag = 0x0800;

  for (const [relativePath, content] of entries) {
    const nameBuf = Buffer.from(relativePath, "utf8");
    const checksum = crc32(content);
    const deflated = zlib.deflateRawSync(content, { level: 6 });
    const useDeflate = deflated.length < content.length;
    const body = useDeflate ? deflated : content;
    const method = useDeflate ? 8 : 0;

    const localHeader = Buffer.alloc(30);
    localHeader.writeUInt32LE(0x04034b50, 0);
    localHeader.writeUInt16LE(20, 4); // version needed 2.0
    localHeader.writeUInt16LE(utf8Flag, 6);
    localHeader.writeUInt16LE(method, 8);
    localHeader.writeUInt16LE(dosTime, 10);
    localHeader.writeUInt16LE(dosDate, 12);
    localHeader.writeUInt32LE(checksum, 14);
    localHeader.writeUInt32LE(body.length, 18);
    localHeader.writeUInt32LE(content.length, 22);
    localHeader.writeUInt16LE(nameBuf.length, 26);
    localHeader.writeUInt16LE(0, 28);

    localParts.push(localHeader, nameBuf, body);

    const centralHeader = Buffer.alloc(46);
    centralHeader.writeUInt32LE(0x02014b50, 0);
    centralHeader.writeUInt16LE(20, 4); // version made by
    centralHeader.writeUInt16LE(20, 6); // version needed
    centralHeader.writeUInt16LE(utf8Flag, 8);
    centralHeader.writeUInt16LE(method, 10);
    centralHeader.writeUInt16LE(dosTime, 12);
    centralHeader.writeUInt16LE(dosDate, 14);
    centralHeader.writeUInt32LE(checksum, 16);
    centralHeader.writeUInt32LE(body.length, 20);
    centralHeader.writeUInt32LE(content.length, 24);
    centralHeader.writeUInt16LE(nameBuf.length, 28);
    centralHeader.writeUInt16LE(0, 30);
    centralHeader.writeUInt16LE(0, 32);
    centralHeader.writeUInt16LE(0, 34);
    centralHeader.writeUInt16LE(0, 36);
    centralHeader.writeUInt32LE(0, 38);
    centralHeader.writeUInt32LE(offset, 42);

    centralParts.push(centralHeader, nameBuf);
    offset += localHeader.length + nameBuf.length + body.length;
  }

  const centralDir = Buffer.concat(centralParts);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(centralDir.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);

  return Buffer.concat([...localParts, centralDir, eocd]);
}

export function sha256Hex(buffer) {
  return crypto.createHash("sha256").update(buffer).digest("hex");
}

function isIgnoredPath(relativePath) {
  const parts = relativePath.split("/");
  return parts.some(
    (part) =>
      part === ".git" ||
      part === "node_modules" ||
      part === "__MACOSX" ||
      part === ".DS_Store",
  );
}

function isPathInsideBase(filePath, basePath) {
  return !basePath || filePath === basePath || filePath.startsWith(`${basePath}/`);
}

function isInsideNestedSkill(filePath, basePath, allBasePaths) {
  return allBasePaths.some(
    (otherBase) =>
      otherBase !== basePath &&
      isPathInsideBase(filePath, otherBase) &&
      (!basePath || isPathInsideBase(otherBase, basePath)),
  );
}

function relativeToBase(filePath, basePath) {
  if (!basePath) return filePath;
  if (filePath === basePath) return null;
  return filePath.startsWith(`${basePath}/`) ? filePath.slice(basePath.length + 1) : null;
}

/**
 * 从文件集合（Map<path, Buffer>）中自动发现所有技能目录。
 * 兼容单技能仓库、多技能仓库（如 anthropics/skills）及嵌套技能目录。
 */
export function discoverSkillsFromFiles(filesMap, subpath = "") {
  const cleanSubpath = normalizeRelativePath(subpath) ?? "";
  const scoped = new Map();
  for (const [filePath, buf] of filesMap.entries()) {
    if (isIgnoredPath(filePath)) continue;
    if (cleanSubpath && !isPathInsideBase(filePath, cleanSubpath)) continue;
    scoped.set(filePath, buf);
  }

  const skillMdPaths = [...scoped.keys()]
    .filter((filePath) => {
      const base = filePath.includes("/") ? filePath.slice(filePath.lastIndexOf("/") + 1) : filePath;
      return base.toLowerCase() === "skill.md";
    })
    .sort();

  const skillBasePaths = skillMdPaths.map((p) => (p.includes("/") ? p.slice(0, p.lastIndexOf("/")) : ""));
  const seenNames = new Set();
  const discovered = [];

  for (let i = 0; i < skillMdPaths.length; i++) {
    const skillMdPath = skillMdPaths[i];
    const basePath = skillBasePaths[i];
    const content = scoped.get(skillMdPath).toString("utf8");
    const check = validateSkillMarkdown(content);

    const skillFiles = new Map();
    let totalSize = 0;
    for (const [filePath, buf] of scoped.entries()) {
      if (isInsideNestedSkill(filePath, basePath, skillBasePaths)) continue;
      const rel = relativeToBase(filePath, basePath);
      if (!rel) continue;
      const targetPath = rel.toLowerCase() === "skill.md" ? "SKILL.md" : rel;
      skillFiles.set(targetPath, buf);
      totalSize += buf.length;
    }

    let valid = check.ok;
    let error = check.ok ? null : check.error;
    if (valid && skillFiles.size > MAX_SKILL_FILES) {
      valid = false;
      error = `文件数过多（${skillFiles.size} > ${MAX_SKILL_FILES}）`;
    } else if (valid && totalSize > MAX_SKILL_BYTES) {
      valid = false;
      error = `体积超过上限（${Math.round(totalSize / 1024)} KB > ${MAX_SKILL_BYTES / 1024 / 1024} MB）`;
    } else if (valid && seenNames.has(check.name)) {
      valid = false;
      error = `同一来源中存在重名技能：${check.name}`;
    }
    if (valid) seenNames.add(check.name);

    discovered.push({
      id: `cand-${i}`,
      valid,
      error,
      name: check.ok ? check.name : basePath.split("/").pop() || `skill-${i + 1}`,
      description: check.ok ? check.description : "",
      compatibility: check.ok ? check.compatibility : undefined,
      subpath: basePath,
      fileCount: skillFiles.size,
      size: totalSize,
      files: skillFiles,
    });
  }

  return discovered;
}

/**
 * 从 GitHub 下载仓库归档包（1 次 HTTP 请求，不占 API 限流配额）。
 * 支持通过 GITHUB_TOKEN 访问私有仓库。
 */
export async function fetchGitHubArchive(info, { token = process.env.GITHUB_TOKEN } = {}) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 30000);
  const encodedRef = encodeURIComponent(info.ref || "HEAD");
  // 使用 github.com/archive 端点，支持 HEAD / 分支 / tag / commit SHA
  const archiveUrl = `https://github.com/${info.owner}/${info.repo}/archive/${encodedRef}.tar.gz`;
  const headers = {
    "User-Agent": "rikkahub-config-server",
    Accept: "application/gzip, application/octet-stream",
  };
  if (token) headers.Authorization = `Bearer ${token}`;

  try {
    const response = await fetch(archiveUrl, {
      headers,
      redirect: "follow",
      signal: controller.signal,
    });
    if (response.status === 404) {
      throw new Error("仓库或分支不存在（私有仓库需在服务端配置 GITHUB_TOKEN）");
    }
    if (!response.ok) {
      throw new Error(`拉取 GitHub 归档失败（HTTP ${response.status}）`);
    }
    const contentLength = Number(response.headers.get("content-length") ?? 0);
    if (contentLength > MAX_ARCHIVE_BYTES) {
      throw new Error(`仓库归档体积超过限制（上限 ${MAX_ARCHIVE_BYTES / 1024 / 1024} MB）`);
    }
    const chunks = [];
    let received = 0;
    for await (const chunk of response.body) {
      received += chunk.length;
      if (received > MAX_ARCHIVE_BYTES) {
        throw new Error(`仓库归档体积超过限制（上限 ${MAX_ARCHIVE_BYTES / 1024 / 1024} MB）`);
      }
      chunks.push(chunk);
    }
    return Buffer.concat(chunks);
  } catch (error) {
    if (error.name === "AbortError") throw new Error("拉取 GitHub 仓库超时");
    throw error;
  } finally {
    clearTimeout(timer);
  }
}

/** 创建服务端技能库持久化管理器 */
export function createSkillStore(skillsDir) {
  const indexPath = path.join(skillsDir, "index.json");
  // 私有技能库（存放全部已导入技能，0700 仅后台进程可见，SSH 工作区用户不可读）
  const filesRoot = path.join(skillsDir, "files");
  const bundlesRoot = path.join(skillsDir, "bundles");
  // 公开只读目录（0755，仅镜像当前已勾选下发的技能；未勾选下发的技能不出现在此目录）
  const publishedRoot = path.join(skillsDir, "published");

  // 技能名经过 validateSkillName 校验，再通过路径前缀检查兜底防穿越
  function resolveSafeChild(root, name) {
    const err = validateSkillName(name);
    if (err) throw new Error(`非法技能名：${err}`);
    const resolvedRoot = path.resolve(root);
    const target = path.resolve(resolvedRoot, name);
    if (!target.startsWith(`${resolvedRoot}${path.sep}`)) {
      throw new Error("技能路径越界");
    }
    return target;
  }

  function bundlePathOf(name) {
    // 用 sha256(name) 当 bundle 文件名，彻底避开任意文件系统特殊字符问题
    const digest = crypto.createHash("sha256").update(name).digest("hex").slice(0, 24);
    return path.join(bundlesRoot, `${digest}.zip`);
  }

  async function readIndex() {
    try {
      const text = await fs.readFile(indexPath, "utf8");
      const parsed = JSON.parse(text);
      return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : {};
    } catch (error) {
      if (error.code === "ENOENT") return {};
      throw error;
    }
  }

  async function writeIndex(index) {
    await fs.mkdir(skillsDir, { recursive: true });
    const tmp = `${indexPath}.${process.pid}.${crypto.randomBytes(4).toString("hex")}.tmp`;
    try {
      await fs.writeFile(tmp, `${JSON.stringify(index, null, 2)}\n`, { encoding: "utf8", mode: 0o600 });
      await fs.rename(tmp, indexPath);
    } catch (error) {
      await fs.unlink(tmp).catch(() => {});
      throw error;
    }
  }

  let writeChain = Promise.resolve();
  function serialize(fn) {
    const run = writeChain.then(fn);
    writeChain = run.catch(() => {});
    return run;
  }

  async function installSkill({ name, description, compatibility, files, source }) {
    return serialize(async () => {
      const err = validateSkillName(name);
      if (err) throw new Error(err);
      if (!files.has("SKILL.md")) throw new Error("缺少 SKILL.md");

      await fs.mkdir(filesRoot, { recursive: true, mode: 0o700 });
      await fs.chmod(filesRoot, 0o700).catch(() => {});
      await fs.mkdir(bundlesRoot, { recursive: true, mode: 0o700 });
      await fs.chmod(bundlesRoot, 0o700).catch(() => {});

      const targetDir = resolveSafeChild(filesRoot, name);
      const stagingDir = path.join(
        filesRoot,
        `.staging.${process.pid}.${crypto.randomBytes(4).toString("hex")}`,
      );
      const backupDir = path.join(
        filesRoot,
        `.backup.${process.pid}.${crypto.randomBytes(4).toString("hex")}`,
      );

      let hasBackup = false;
      try {
        await fs.mkdir(stagingDir, { recursive: true, mode: 0o755 });
        await fs.chmod(stagingDir, 0o755).catch(() => {});
        const createdDirs = new Set([path.resolve(stagingDir)]);
        for (const [relPath, buf] of files.entries()) {
          const clean = normalizeRelativePath(relPath);
          if (!clean) throw new Error(`非法文件路径：${relPath}`);
          const fileTarget = path.resolve(stagingDir, clean);
          if (!fileTarget.startsWith(`${path.resolve(stagingDir)}${path.sep}`)) {
            throw new Error(`文件路径越界：${relPath}`);
          }
          const parentDir = path.dirname(fileTarget);
          await fs.mkdir(parentDir, { recursive: true, mode: 0o755 });
          // 显式设 0755/0644（带 shebang 的脚本给 0755），确保同机 SSH 工作区非特权用户只读可执行、不能改写
          let cur = parentDir;
          while (!createdDirs.has(cur) && cur.startsWith(path.resolve(stagingDir))) {
            await fs.chmod(cur, 0o755).catch(() => {});
            createdDirs.add(cur);
            cur = path.dirname(cur);
          }
          const isExecutableScript = buf.length >= 2 && buf[0] === 0x23 && buf[1] === 0x21; // "#!"
          await fs.writeFile(fileTarget, buf, { mode: isExecutableScript ? 0o755 : 0o644 });
          await fs.chmod(fileTarget, isExecutableScript ? 0o755 : 0o644).catch(() => {});
        }

        const zipBuffer = buildDeterministicZip(files);
        const sha256 = sha256Hex(zipBuffer);
        const bundleFile = bundlePathOf(name);
        const bundleTmp = `${bundleFile}.${process.pid}.${crypto.randomBytes(4).toString("hex")}.tmp`;
        await fs.writeFile(bundleTmp, zipBuffer, { mode: 0o600 });
        await fs.rename(bundleTmp, bundleFile);

        try {
          await fs.access(targetDir);
          await fs.rename(targetDir, backupDir);
          hasBackup = true;
        } catch {
          // 首次安装，原目录不存在
        }
        await fs.rename(stagingDir, targetDir);
        if (hasBackup) await fs.rm(backupDir, { recursive: true, force: true }).catch(() => {});

        const index = await readIndex();
        const now = new Date().toISOString();
        const prev = index[name];
        const entry = {
          name,
          description,
          ...(compatibility ? { compatibility } : {}),
          sha256,
          size: zipBuffer.length,
          fileCount: files.size,
          files: [...files.keys()].sort(),
          source: source ?? prev?.source ?? null,
          importedAt: prev?.importedAt ?? now,
          updatedAt: now,
        };
        index[name] = entry;
        await writeIndex(index);
        return entry;
      } catch (error) {
        if (hasBackup) {
          await fs.rename(backupDir, targetDir).catch(() => {});
        }
        await fs.rm(stagingDir, { recursive: true, force: true }).catch(() => {});
        throw error;
      }
    });
  }

  async function removeSkill(name) {
    return serialize(async () => {
      const index = await readIndex();
      if (!Object.hasOwn(index, name)) return false;
      const targetDir = resolveSafeChild(filesRoot, name);
      const bundleFile = bundlePathOf(name);
      await fs.rm(targetDir, { recursive: true, force: true });
      await fs.unlink(bundleFile).catch(() => {});
      delete index[name];
      await writeIndex(index);
      return true;
    });
  }

  async function listSkills() {
    const index = await readIndex();
    return Object.values(index).sort((a, b) => a.name.localeCompare(b.name));
  }

  async function getSkill(name) {
    const index = await readIndex();
    return Object.hasOwn(index, name) ? index[name] : null;
  }

  async function readSkillBundle(name) {
    const meta = await getSkill(name);
    if (!meta) return null;
    const bundleFile = bundlePathOf(name);
    try {
      const buffer = await fs.readFile(bundleFile);
      return { meta, buffer };
    } catch {
      return null;
    }
  }

  async function readSkillPreview(name) {
    const meta = await getSkill(name);
    if (!meta) return null;
    const targetDir = resolveSafeChild(filesRoot, name);
    const skillMd = await fs.readFile(path.join(targetDir, "SKILL.md"), "utf8");
    return { ...meta, content: skillMd };
  }

  /**
   * 把当前已勾选下发的技能同步镜像到 publishedRoot（0755/0644 只读），
   * 并清理所有未勾选下发或已删除的技能目录，确保同机 SSH 工作区里的 AI 看不到未下发的技能。
   */
  async function syncPublishedSkills(activeSkillNames) {
    return serialize(async () => {
      await fs.mkdir(publishedRoot, { recursive: true, mode: 0o755 });
      await fs.chmod(publishedRoot, 0o755).catch(() => {});
      // 确保私有技能库目录收紧为 0700
      await fs.chmod(filesRoot, 0o700).catch(() => {});
      await fs.chmod(bundlesRoot, 0o700).catch(() => {});

      const index = await readIndex();
      const allowed = new Set(
        [...(activeSkillNames ?? [])].filter((name) => Object.hasOwn(index, name)),
      );

      // 1. 移除 published/ 中不再下发的目录或残留临时目录
      const existingEntries = await fs.readdir(publishedRoot, { withFileTypes: true }).catch(() => []);
      for (const entry of existingEntries) {
        if (!allowed.has(entry.name)) {
          await fs.rm(path.join(publishedRoot, entry.name), { recursive: true, force: true });
        }
      }

      // 2. 逐个原子同步当前下发技能到 published/<name>/（只读权限）
      for (const name of allowed) {
        const srcDir = resolveSafeChild(filesRoot, name);
        const dstDir = resolveSafeChild(publishedRoot, name);
        const stageDir = path.join(
          publishedRoot,
          `.staging.${process.pid}.${crypto.randomBytes(4).toString("hex")}`,
        );
        const backupDir = path.join(
          publishedRoot,
          `.backup.${process.pid}.${crypto.randomBytes(4).toString("hex")}`,
        );
        let hasBackup = false;
        try {
          await copyDirReadOnly(srcDir, stageDir);
          try {
            await fs.access(dstDir);
            await fs.rename(dstDir, backupDir);
            hasBackup = true;
          } catch {
            // 首次发布该技能
          }
          await fs.rename(stageDir, dstDir);
          if (hasBackup) await fs.rm(backupDir, { recursive: true, force: true }).catch(() => {});
        } catch (error) {
          if (hasBackup) await fs.rename(backupDir, dstDir).catch(() => {});
          await fs.rm(stageDir, { recursive: true, force: true }).catch(() => {});
          throw error;
        }
      }

      return [...allowed].sort();
    });
  }

  async function copyDirReadOnly(srcDir, dstDir) {
    await fs.mkdir(dstDir, { recursive: true, mode: 0o755 });
    await fs.chmod(dstDir, 0o755).catch(() => {});
    const entries = await fs.readdir(srcDir, { withFileTypes: true });
    for (const entry of entries) {
      const srcPath = path.join(srcDir, entry.name);
      const dstPath = path.join(dstDir, entry.name);
      if (entry.isDirectory()) {
        await copyDirReadOnly(srcPath, dstPath);
      } else if (entry.isFile()) {
        const buf = await fs.readFile(srcPath);
        const isExec = buf.length >= 2 && buf[0] === 0x23 && buf[1] === 0x21;
        const mode = isExec ? 0o755 : 0o644;
        await fs.writeFile(dstPath, buf, { mode });
        await fs.chmod(dstPath, mode).catch(() => {});
      }
    }
  }

  return {
    skillsDir,
    publishedRoot,
    readIndex,
    listSkills,
    getSkill,
    installSkill,
    removeSkill,
    readSkillBundle,
    readSkillPreview,
    syncPublishedSkills,
  };
}
