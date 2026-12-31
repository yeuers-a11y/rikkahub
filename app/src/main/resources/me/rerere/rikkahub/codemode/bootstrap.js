const fs = require("fs");
const http = require("http");
const https = require("https");
const path = require("path");
const readline = require("readline");
const vm = require("vm");
const zlib = require("zlib");

const PREFIX = "{{RPC_FRAME_PREFIX}}";
const initialCwd = process.cwd();
const outPath = process.env.RIKKAHUB_CODE_OUT || "";
let outFd = null;
let outFdWritable = false;
let stdoutReadPos = 0;
if (outPath && fs.existsSync(outPath)) {
  try {
    outFd = fs.openSync(outPath, "r+");
    outFdWritable = true;
  } catch (_) {
    outFd = fs.openSync(outPath, "r");
  }
  try { fs.unlinkSync(outPath); } catch (_) {}
}

class ToolError extends Error {
  constructor(message, options = {}) {
    const baseMsg = String(message || "Tool call failed");
    const hint = options && options.hint ? String(options.hint) : null;
    const display = hint && !baseMsg.includes(hint) ? baseMsg + "\n[Hint] " + hint : baseMsg;
    super(display);
    this.name = "ToolError";
    this.code = String((options && options.code) || "tool_error");
    this.rawMessage = baseMsg;
    this.hint = hint;
    this.data = options && Object.prototype.hasOwnProperty.call(options, "data") ? options.data : null;
    this.tool = options && options.tool ? String(options.tool) : null;
  }
  toJSON() {
    const err = { code: this.code, message: this.rawMessage };
    if (this.hint) err.hint = this.hint;
    if (this.tool) err.tool = this.tool;
    if (this.data !== null) err.data = this.data;
    return { error: err };
  }
}

function sendFrame(obj) {
  fs.writeSync(3, PREFIX + JSON.stringify(obj) + "\n", "utf8");
}

function readNewStdout(limit) {
  if (outFd === null) return "";
  const stat = fs.fstatSync(outFd);
  const available = Math.max(0, stat.size - stdoutReadPos);
  if (available === 0) return "";
  const maxBytes = Math.min(limit * 4 + 16, 1024 * 1024);
  const toRead = Math.min(available, maxBytes);
  const buf = Buffer.allocUnsafe(toRead);
  let total = 0;
  while (total < toRead) {
    const n = fs.readSync(outFd, buf, total, toRead - total, stdoutReadPos + total);
    if (n <= 0) break;
    total += n;
  }
  const truncatedByBytes = available > maxBytes;
  const text = buf.toString("utf8", 0, total);
  if (outFdWritable) {
    // 配合 shell 的 1>> (O_APPEND)，每轮读完即截断归零，常驻 REPL 临时文件不会无限膨胀
    try {
      fs.ftruncateSync(outFd, 0);
      stdoutReadPos = 0;
    } catch (_) {
      stdoutReadPos = stat.size;
    }
  } else {
    stdoutReadPos = stat.size;
  }
  if (text.length > limit || truncatedByBytes) {
    return text.slice(0, limit) + "\n[stdout truncated]";
  }
  return text;
}

function sampleLargeValue(value, depth = 0) {
  if (depth >= 4) return String(value).slice(0, 120);
  if (typeof value === "string" && value.length > 1000) {
    return value.slice(0, 1000) + "... [truncated " + (value.length - 1000) + " chars]";
  }
  if (Array.isArray(value) && value.length > 8) {
    return {
      _truncatedArray: true,
      totalCount: value.length,
      sample: value.slice(0, 5).concat(value.slice(-1)).map((x) => sampleLargeValue(x, depth + 1)),
    };
  }
  if (value && typeof value === "object") {
    const keys = Object.keys(value);
    const out = {};
    for (let i = 0; i < Math.min(keys.length, 40); i++) {
      out[keys[i]] = sampleLargeValue(value[keys[i]], depth + 1);
    }
    if (keys.length > 40) out._omittedKeys = keys.length - 40;
    return out;
  }
  return value;
}

function serializeResult(value) {
  if (value === undefined || value === null) return null;
  try {
    const text = JSON.stringify(value);
    if (text === undefined) return String(value);
    if (text.length > 65536) {
      const sampled = sampleLargeValue(value);
      const sampledText = JSON.stringify(sampled);
      if (sampledText && sampledText.length <= 65536) return JSON.parse(sampledText);
      return text.slice(0, 65536) + "... [result truncated]";
    }
    return JSON.parse(text);
  } catch (_) {
    const s = String(value);
    return s.length > 65536 ? s.slice(0, 65536) + "... [result truncated]" : s;
  }
}

const rpcIn = fs.createReadStream(null, { fd: 4, encoding: "utf8", autoClose: false });
const rl = readline.createInterface({ input: rpcIn, crlfDelay: Infinity });

let nextId = 1;
const pending = new Map();
let initialized = false;
let persistent = false;
let finished = false;
let baseGlobalKeys = new Set();
let execQueue = Promise.resolve();

function rpcRequest(frame) {
  return new Promise((resolve, reject) => {
    const id = nextId++;
    pending.set(id, { resolve, reject });
    try {
      sendFrame(Object.assign({}, frame, { id }));
    } catch (e) {
      pending.delete(id);
      reject(e);
    }
  });
}

function callTool(name, args = {}, options = {}) {
  const frame = {
    type: "call",
    name: String(name),
    args: args && typeof args === "object" ? args : {},
  };
  if (options && typeof options === "object") {
    if (options.timeoutMs !== undefined && options.timeoutMs !== null) {
      frame.timeoutMs = Number(options.timeoutMs);
    } else if (options.timeout !== undefined && options.timeout !== null) {
      const t = Number(options.timeout);
      frame.timeoutMs = t <= 300 ? Math.round(t * 1000) : Math.round(t);
    }
    if (options.retries !== undefined && options.retries !== null) {
      frame.retries = Number(options.retries);
    }
  }
  return rpcRequest(frame);
}

async function callToolsParallel(calls, options = {}) {
  const items = Array.from(calls || []);
  if (items.length === 0) return [];
  const rawConc = Number((options && (options.concurrency || options.maxWorkers || options.max_workers)) || 8);
  const concurrency = Math.max(1, Math.min(Number.isFinite(rawConc) ? Math.floor(rawConc) : 8, 16, items.length));
  const returnErrors = Boolean(options && (options.returnErrors || options.return_errors));
  const results = new Array(items.length);
  let nextIdx = 0;

  async function worker() {
    while (true) {
      const idx = nextIdx++;
      if (idx >= items.length) return;
      const item = items[idx];
      try {
        let val;
        if (Array.isArray(item)) {
          val = await callTool(item[0], item[1] || {});
        } else if (item && typeof item === "object") {
          val = await callTool(item.name, item.args || item.arguments || {}, {
            timeoutMs: item.timeoutMs,
            timeout: item.timeout,
            retries: item.retries,
          });
        } else {
          throw new TypeError("Each call item must be [name, args] or { name, args }");
        }
        results[idx] = returnErrors ? { ok: true, result: val } : val;
      } catch (err) {
        if (returnErrors && err instanceof ToolError) {
          results[idx] = { ok: false, error: err.toJSON().error };
        } else if (returnErrors) {
          results[idx] = { ok: false, error: { code: "tool_error", message: err && err.message ? err.message : String(err) } };
        } else {
          throw err;
        }
      }
    }
  }

  const workers = [];
  for (let i = 0; i < concurrency; i++) workers.push(worker());
  await Promise.all(workers);
  return results;
}

function searchTools(opts = {}) {
  const o = typeof opts === "string" ? { query: opts } : (opts || {});
  const frame = {
    type: "inspect",
    op: "search",
    query: String(o.query || ""),
    readOnly: Boolean(o.readOnly || o.read_only || false),
    detail: String(o.detail || "compact"),
    limit: Number(o.limit || 15),
  };
  if (o.names !== undefined && o.names !== null) {
    frame.names = Array.isArray(o.names) ? o.names : [String(o.names)];
  }
  if (o.servers !== undefined && o.servers !== null) {
    frame.servers = Array.isArray(o.servers) ? o.servers : [String(o.servers)];
  }
  if (o.includeDependencies !== undefined || o.include_dependencies !== undefined) {
    frame.includeDependencies = Boolean(o.includeDependencies !== undefined ? o.includeDependencies : o.include_dependencies);
  }
  return rpcRequest(frame);
}

function describeTool(name, opts = {}) {
  const names = Array.isArray(name) ? name : [String(name)];
  const o = opts || {};
  return rpcRequest({
    type: "inspect",
    op: "describe",
    names,
    includeDependencies: o.includeDependencies !== undefined ? Boolean(o.includeDependencies) : (o.include_dependencies !== undefined ? Boolean(o.include_dependencies) : true),
    detail: String(o.detail || "compact"),
  });
}

function listTools(opts = {}) {
  const o = opts || {};
  return searchTools({
    query: "",
    servers: o.server ? (Array.isArray(o.server) ? o.server : [o.server]) : o.servers,
    readOnly: Boolean(o.readOnly || o.read_only || false),
    detail: "summary",
    limit: Number(o.limit || 50),
  });
}

function progress(message, current = null, total = null) {
  const frame = { type: "progress", message: String(message || "") };
  if (current !== null && current !== undefined) frame.current = Number(current);
  if (total !== null && total !== undefined) frame.total = Number(total);
  sendFrame(frame);
}

function resolveEmitPath(rawPath) {
  const text = String(rawPath);
  const trimmed = text.trim();
  if (!trimmed || text.includes("\u0000") || trimmed.startsWith("/") || trimmed.startsWith("\\")) {
    return text;
  }
  try {
    const curCwd = process.cwd();
    if (curCwd !== initialCwd) {
      const relCwd = path.relative(initialCwd, curCwd).replace(/\\/g, "/");
      if (relCwd && relCwd !== ".") {
        return relCwd + "/" + trimmed;
      }
    }
  } catch (_) {}
  return text;
}

function showImage(filePath, caption = null) {
  const frame = { type: "emit", kind: "image", path: resolveEmitPath(filePath) };
  if (caption !== null && caption !== undefined) frame.caption = String(caption);
  return rpcRequest(frame);
}

function emitFile(filePath, caption = null) {
  const frame = { type: "emit", kind: "file", path: resolveEmitPath(filePath) };
  if (caption !== null && caption !== undefined) frame.caption = String(caption);
  return rpcRequest(frame);
}

function stageAction(name, args = {}, summary = "") {
  return rpcRequest({
    type: "stage",
    name: String(name),
    args: args && typeof args === "object" ? args : {},
    summary: String(summary || ""),
  });
}

function makeToolFn(fullName) {
  const fn = (args = {}, options = {}) => callTool(fullName, args, options);
  fn.schema = (opts = {}) => describeTool(fullName, opts);
  return fn;
}

const mcp = new Proxy({}, {
  get(_, server) {
    return new Proxy({}, {
      get(__, tool) {
        return makeToolFn("mcp__" + String(server) + "__" + String(tool));
      },
    });
  },
});

const tools = new Proxy({}, {
  get(_, tool) {
    return makeToolFn(String(tool));
  },
});

function formatLocalExpiry(date) {
  const pad = (n) => String(n).padStart(2, "0");
  return (
    date.getFullYear() + "-" + pad(date.getMonth() + 1) + "-" + pad(date.getDate()) +
    " " + pad(date.getHours()) + ":" + pad(date.getMinutes())
  );
}

const DEFAULT_ARTIFACT_MAX_BYTES = 20 * 1024 * 1024;

function parseArtifactExpiry(raw) {
  if (raw === null || raw === undefined || raw === "") return null;
  if (typeof raw === "boolean") {
    throw new TypeError("loadArtifact: invalid expires_at value (boolean)");
  }
  if (typeof raw === "number") {
    if (!Number.isFinite(raw) || raw <= 0) {
      throw new RangeError("loadArtifact: invalid numeric expires_at '" + raw + "'");
    }
    const ms = raw >= 1e11 ? raw : raw * 1000;
    return new Date(ms);
  }
  if (typeof raw !== "string") {
    throw new TypeError("loadArtifact: unsupported expires_at type '" + typeof raw + "'");
  }
  const trimmed = raw.trim();
  if (!trimmed) return null;
  const parsed = new Date(trimmed);
  if (!Number.isNaN(parsed.getTime())) return parsed;
  const asNum = Number(trimmed);
  if (Number.isFinite(asNum) && asNum > 0) {
    return new Date(asNum >= 1e11 ? asNum : asNum * 1000);
  }
  return null;
}

function fetchHttpBuffer(rawUrl, headers, timeoutMs, maxBytes, redirectsLeft) {
  return new Promise((resolve, reject) => {
    let settled = false;
    const doneResolve = (v) => { if (!settled) { settled = true; resolve(v); } };
    const doneReject = (e) => { if (!settled) { settled = true; reject(e); } };

    let parsed;
    try {
      parsed = new URL(rawUrl);
    } catch (_) {
      doneReject(new Error("loadArtifact: invalid URL '" + rawUrl + "'"));
      return;
    }
    if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
      doneReject(new Error("loadArtifact: unsupported URL scheme '" + parsed.protocol + "'"));
      return;
    }
    const transport = parsed.protocol === "https:" ? https : http;
    const req = transport.request(
      parsed,
      {
        method: "GET",
        headers: Object.assign(
          { "Accept-Encoding": "gzip, deflate", "User-Agent": "RikkaHub-CodeMode/1.0" },
          headers || {}
        ),
        timeout: timeoutMs,
      },
      (res) => {
        const status = res.statusCode || 0;
        if (status >= 300 && status < 400 && res.headers.location && redirectsLeft > 0) {
          res.resume();
          const nextUrl = new URL(res.headers.location, parsed).toString();
          fetchHttpBuffer(nextUrl, headers, timeoutMs, maxBytes, redirectsLeft - 1).then(doneResolve, doneReject);
          return;
        }
        const contentLen = Number(res.headers["content-length"]);
        if (Number.isFinite(contentLen) && contentLen > maxBytes) {
          res.resume();
          req.destroy();
          doneReject(
            new ToolError(
              "loadArtifact: response size " + contentLen + " bytes exceeds limit (" + maxBytes + " bytes)",
              { code: "artifact_too_large" }
            )
          );
          return;
        }
        const chunks = [];
        let totalBytes = 0;
        res.on("data", (c) => {
          totalBytes += c.length;
          if (totalBytes > maxBytes) {
            req.destroy();
            doneReject(
              new ToolError(
                "loadArtifact: response exceeds limit (" + maxBytes + " bytes)",
                { code: "artifact_too_large" }
              )
            );
            return;
          }
          chunks.push(c);
        });
        res.on("end", () => {
          if (settled) return;
          const buf = Buffer.concat(chunks);
          if (status < 200 || status >= 300) {
            doneReject(new ToolError("loadArtifact HTTP " + status + ": " + buf.toString("utf8", 0, 500), { code: "http_error" }));
            return;
          }
          doneResolve({
            buffer: buf,
            contentType: String(res.headers["content-type"] || "").toLowerCase(),
            contentEncoding: String(res.headers["content-encoding"] || "").toLowerCase(),
          });
        });
        res.on("error", doneReject);
      }
    );
    req.on("timeout", () => req.destroy(new ToolError("loadArtifact timed out after " + timeoutMs + "ms", { code: "timeout" })));
    req.on("error", (err) => {
      if (err instanceof ToolError) {
        doneReject(err);
      } else {
        doneReject(new ToolError("loadArtifact network error: " + (err && err.message ? err.message : String(err)), { code: "network_error" }));
      }
    });
    req.end();
  });
}

function decompressBufferBounded(buf, encoding, maxBytes) {
  const isSizeErr = (e) =>
    e && (e.code === "ERR_BUFFER_OUT_OF_BOUNDS" || String(e.message || "").includes("maxOutputLength"));
  if (encoding.includes("gzip")) {
    try {
      return zlib.gunzipSync(buf, { maxOutputLength: maxBytes });
    } catch (e) {
      if (isSizeErr(e)) {
        throw new ToolError("loadArtifact: decompressed payload exceeds limit (" + maxBytes + " bytes)", { code: "artifact_too_large" });
      }
      throw new ToolError("loadArtifact failed to decompress gzip payload: " + (e && e.message ? e.message : String(e)), { code: "decompress_error" });
    }
  }
  if (encoding.includes("deflate")) {
    try {
      return zlib.inflateSync(buf, { maxOutputLength: maxBytes });
    } catch (e1) {
      if (isSizeErr(e1)) {
        throw new ToolError("loadArtifact: decompressed payload exceeds limit (" + maxBytes + " bytes)", { code: "artifact_too_large" });
      }
      try {
        return zlib.inflateRawSync(buf, { maxOutputLength: maxBytes });
      } catch (e2) {
        if (isSizeErr(e2)) {
          throw new ToolError("loadArtifact: decompressed payload exceeds limit (" + maxBytes + " bytes)", { code: "artifact_too_large" });
        }
        throw new ToolError("loadArtifact failed to decompress deflate payload: " + (e2 && e2.message ? e2.message : String(e2)), { code: "decompress_error" });
      }
    }
  }
  return buf;
}

async function loadArtifact(source, options = {}) {
  let url = "";
  let fmt = "";
  let expiresAt = null;
  if (typeof source === "string") {
    url = source.trim();
  } else if (source && typeof source === "object") {
    const artifact = source.artifact && typeof source.artifact === "object" ? source.artifact : source;
    url = String(artifact.url || "").trim();
    fmt = String(artifact.format || "").toLowerCase();
    if (artifact.expires_at !== undefined && artifact.expires_at !== null) {
      expiresAt = artifact.expires_at;
    } else if (artifact.expiresAt !== undefined && artifact.expiresAt !== null) {
      expiresAt = artifact.expiresAt;
    }
  } else {
    throw new TypeError("loadArtifact expects a URL string, an artifact object, or a tool response containing 'artifact'");
  }
  if (!url) throw new Error("loadArtifact: artifact url is missing");
  const exp = parseArtifactExpiry(expiresAt);
  if (exp !== null && Date.now() >= exp.getTime()) {
    throw new ToolError(
      "Artifact expired at " + formatLocalExpiry(exp) + " (" + expiresAt + "); re-run the source tool to obtain a fresh link.",
      { code: "artifact_expired" }
    );
  }
  const maxBytes = Number((options && (options.maxBytes || options.max_bytes)) || DEFAULT_ARTIFACT_MAX_BYTES);
  if (!Number.isFinite(maxBytes) || maxBytes <= 0) {
    throw new RangeError("loadArtifact: maxBytes must be positive");
  }
  const timeoutMs = Number((options && (options.timeoutMs || options.timeout * 1000)) || 30000);
  const res = await fetchHttpBuffer(url, options && options.headers, timeoutMs, maxBytes, 5);
  const buf = decompressBufferBounded(res.buffer, res.contentEncoding, maxBytes);
  const text = buf.toString("utf8");
  if (options && (options.asText || options.as_text)) return text;
  const trimmed = text.trimStart();
  const looksJson = fmt === "json" || res.contentType.includes("json") || trimmed.startsWith("{") || trimmed.startsWith("[");
  if (looksJson) {
    try {
      return JSON.parse(text);
    } catch (e) {
      if (fmt === "json") throw e;
    }
  }
  return text;
}

rl.on("close", () => {
  for (const [, p] of pending) {
    p.reject(new ToolError("Host RPC channel closed", { code: "rpc_closed" }));
  }
  pending.clear();
  if (!finished) {
    process.exit(137);
  }
});

const JS_RESERVED = new Set([
  "await", "break", "case", "catch", "class", "const", "continue", "debugger", "default", "delete",
  "do", "else", "enum", "export", "extends", "false", "finally", "for", "function", "if", "import",
  "in", "instanceof", "let", "new", "null", "return", "static", "super", "switch", "this", "throw",
  "true", "try", "typeof", "var", "void", "while", "with", "yield", "arguments", "eval",
]);

function initGlobalContext(builtinTools) {
  const sdk = {
    require,
    callTool,
    call_tool: callTool,
    callToolsParallel,
    call_tools_parallel: callToolsParallel,
    searchTools,
    search_tools: searchTools,
    describeTool,
    describe_tool: describeTool,
    listTools,
    list_tools: listTools,
    progress,
    showImage,
    show_image: showImage,
    emitFile,
    emit_file: emitFile,
    stageAction,
    stage_action: stageAction,
    loadArtifact,
    load_artifact: loadArtifact,
    mcp,
    tools,
    ToolError,
    state: {},
  };
  Object.assign(globalThis, sdk);
  if (Array.isArray(builtinTools)) {
    for (const name of builtinTools) {
      if (
        typeof name === "string" &&
        /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(name) &&
        !JS_RESERVED.has(name) &&
        !Object.prototype.hasOwnProperty.call(globalThis, name)
      ) {
        globalThis[name] = makeToolFn(name);
      }
    }
  }
  baseGlobalKeys = new Set(Object.keys(globalThis));
}

function summarizeGlobalVars() {
  const maxItems = 20;
  const maxNameChars = 120;
  const maxDescriptorChars = 120;
  const out = Object.create(null);
  let count = 0;

  function boundedText(value, limit) {
    let text;
    try {
      text = String(value);
    } catch (_) {
      text = "unknown";
    }
    if (text.length > limit) return text.slice(0, Math.max(0, limit - 3)) + "...";
    return text;
  }

  function describeValue(v) {
    try {
      if (Array.isArray(v)) return boundedText("Array[" + v.length + "]", maxDescriptorChars);
      if (v === null) return "null";
      if (typeof v === "object") {
        return boundedText("Object[" + Object.keys(v).length + "]", maxDescriptorChars);
      }
      return boundedText(typeof v, maxDescriptorChars);
    } catch (_) {
      return typeof v === "object" && v !== null ? "Object" : "unknown";
    }
  }

  function add(key, value) {
    if (count >= maxItems) return;
    const safeKey = boundedText(key, maxNameChars);
    if (Object.prototype.hasOwnProperty.call(out, safeKey)) return;
    out[safeKey] = describeValue(value);
    count++;
  }

  let globalKeys;
  try {
    globalKeys = Object.keys(globalThis);
  } catch (_) {
    globalKeys = [];
  }
  for (const k of globalKeys) {
    if (baseGlobalKeys.has(k) || k.startsWith("_")) continue;
    let value;
    try {
      value = globalThis[k];
    } catch (_) {
      continue;
    }
    add(k, value);
    if (count >= maxItems) break;
  }
  try {
    if (globalThis.state && typeof globalThis.state === "object") {
      for (const k of Object.keys(globalThis.state)) {
        if (count >= maxItems) break;
        let value;
        try {
          value = globalThis.state[k];
        } catch (_) {
          continue;
        }
        add("state." + k, value);
      }
    }
  } catch (_) {
    // 自定义 Proxy/getter 不能让本来成功的脚本因摘要失败
  }
  return out;
}

async function runExec(codeStr, maxStdout, execId, includeVars) {
  try {
    const wrapped = "(async () => {\n" + (codeStr || "") + "\n})()";
    const ret = await vm.runInThisContext(wrapped, { filename: "<code_mode>" });
    await new Promise((r) => process.stdout.write("", r));
    const frame = {
      type: "done",
      ok: true,
      stdout: readNewStdout(maxStdout),
      result: serializeResult(ret),
    };
    if (execId !== undefined && execId !== null) frame.execId = execId;
    if (includeVars) frame.variables = summarizeGlobalVars();
    sendFrame(frame);
  } catch (err) {
    await new Promise((r) => process.stdout.write("", r));
    const frame = {
      type: "done",
      ok: false,
      stdout: readNewStdout(maxStdout),
      error: err && err.stack ? String(err.stack) : String(err),
    };
    if (execId !== undefined && execId !== null) frame.execId = execId;
    if (includeVars) frame.variables = summarizeGlobalVars();
    sendFrame(frame);
  }
}

rl.on("line", (line) => {
  const trimmed = line.trim();
  if (!trimmed) return;
  let msg;
  try {
    msg = JSON.parse(trimmed);
  } catch (_) {
    return;
  }
  if (!initialized && msg.type === "init") {
    initialized = true;
    persistent = Boolean(msg.persistent);
    initGlobalContext(msg.builtinTools);
    if (!persistent) {
      execQueue = execQueue.then(async () => {
        await runExec(msg.code || "", Number(msg.maxStdoutChars || 65536), msg.execId, false);
        finished = true;
        rl.close();
        process.exit(0);
      });
    } else if (msg.code) {
      execQueue = execQueue.then(() => runExec(msg.code, Number(msg.maxStdoutChars || 65536), msg.execId, true));
    }
    return;
  }
  if (msg.type === "exec" && persistent) {
    execQueue = execQueue.then(() => runExec(msg.code || "", Number(msg.maxStdoutChars || 65536), msg.execId, true));
    return;
  }
  if (msg.type === "shutdown") {
    finished = true;
    rl.close();
    process.exit(0);
    return;
  }
  if (msg.type === "response") {
    const p = pending.get(msg.id);
    if (!p) return;
    pending.delete(msg.id);
    if (!msg.ok) {
      p.reject(
        new ToolError(msg.error || "Tool call failed", {
          code: msg.errorCode || "tool_error",
          hint: msg.hint || null,
          data: Object.prototype.hasOwnProperty.call(msg, "data") ? msg.data : null,
          tool: msg.tool || null,
        })
      );
    } else if (Object.prototype.hasOwnProperty.call(msg, "json")) {
      p.resolve(msg.json);
    } else if (typeof msg.filePath === "string" && msg.filePath) {
      let content;
      try {
        content = fs.readFileSync(msg.filePath, "utf8");
      } catch (readErr) {
        p.reject(
          new ToolError("Failed to read spilled tool output: " + (readErr && readErr.message ? readErr.message : String(readErr)), {
            code: "payload_read_error",
          })
        );
        return;
      } finally {
        try { fs.unlinkSync(msg.filePath); } catch (_) {}
      }
      if (msg.parseJson) {
        try {
          p.resolve(JSON.parse(content));
          return;
        } catch (_) {}
      }
      p.resolve(content);
    } else {
      p.resolve(msg.text || "");
    }
  }
});
