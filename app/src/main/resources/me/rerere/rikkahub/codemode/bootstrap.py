import ast, builtins, concurrent.futures, datetime, gzip, importlib, importlib.util, json, keyword, math, os, queue, shutil, subprocess, sys, threading, traceback, urllib.error, urllib.parse, urllib.request, uuid, zlib

PREFIX = "{{RPC_FRAME_PREFIX}}"
_initial_cwd = os.getcwd()
_rpc_out = os.fdopen(3, "w", encoding="utf-8", buffering=1)
_rpc_in = os.fdopen(4, "r", encoding="utf-8", buffering=1)
_out_path = os.environ.get("RIKKAHUB_CODE_OUT", "")
_out_reader = None
if _out_path and os.path.exists(_out_path):
    # 打开读句柄后立即 unlink，即使进程被 SIGKILL 强杀也不在 /tmp 遗留临时文件
    _out_reader = open(_out_path, "r", encoding="utf-8", errors="replace")
    try:
        os.unlink(_out_path)
    except OSError:
        pass

class ToolError(RuntimeError):
    def __init__(self, message, code="tool_error", hint=None, data=None, tool=None):
        self.code = str(code or "tool_error")
        self.message = str(message or "Tool call failed")
        self.hint = str(hint) if hint else None
        self.data = data
        self.tool = str(tool) if tool else None
        display = self.message
        if self.hint and self.hint not in display:
            display = f"{display}\n[Hint] {self.hint}"
        super().__init__(display)

    def to_dict(self):
        err = {"code": self.code, "message": self.message}
        if self.hint:
            err["hint"] = self.hint
        if self.tool:
            err["tool"] = self.tool
        if self.data is not None:
            err["data"] = self.data
        return {"error": err}

_write_lock = threading.Lock()
_state_lock = threading.Lock()
_next_id = 1
_pending = {}
_exec_queue = queue.Queue()
_closed = False
_finished = False
_UNSET = object()

def _sanitize_json(value):
    if isinstance(value, float):
        if math.isnan(value):
            return "NaN"
        if math.isinf(value):
            return "Infinity" if value > 0 else "-Infinity"
        return value
    if isinstance(value, dict):
        return {str(k): _sanitize_json(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_sanitize_json(v) for v in value]
    return value

def _send(obj):
    line = PREFIX + json.dumps(_sanitize_json(obj), ensure_ascii=False, allow_nan=False) + "\n"
    with _write_lock:
        _rpc_out.write(line)
        _rpc_out.flush()

def _rpc_request(frame, tool_label=None):
    global _next_id
    ev = threading.Event()
    slot = [ev, None]
    with _state_lock:
        if _closed:
            raise ToolError("Host RPC channel closed", code="rpc_closed", tool=tool_label)
        req_id = _next_id
        _next_id += 1
        _pending[req_id] = slot
    frame["id"] = req_id
    _send(frame)
    ev.wait()
    resp = slot[1] or {"ok": False, "error": "No response from host", "errorCode": "rpc_closed"}
    if not resp.get("ok"):
        raise ToolError(
            message=resp.get("error") or "RPC request failed",
            code=resp.get("errorCode") or "tool_error",
            hint=resp.get("hint"),
            data=resp.get("data"),
            tool=resp.get("tool") or tool_label,
        )
    if "json" in resp:
        return resp["json"]
    if "filePath" in resp:
        file_path = resp["filePath"]
        try:
            with open(file_path, "r", encoding="utf-8", errors="replace") as f:
                content = f.read()
        finally:
            try:
                os.unlink(file_path)
            except OSError:
                pass
        if resp.get("parseJson"):
            try:
                return json.loads(content)
            except Exception:
                return content
        return content
    return resp.get("text", "")

def _reader_loop():
    global _closed
    try:
        for line in _rpc_in:
            line = line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except Exception:
                continue
            mtype = msg.get("type")
            if mtype == "response":
                req_id = msg.get("id")
                with _state_lock:
                    slot = _pending.pop(req_id, None)
                if slot is not None:
                    slot[1] = msg
                    slot[0].set()
            elif mtype == "exec":
                _exec_queue.put(msg)
            elif mtype == "shutdown":
                _exec_queue.put(None)
                break
    finally:
        with _state_lock:
            _closed = True
            done_already = _finished
            leftover = list(_pending.values())
            _pending.clear()
        for slot in leftover:
            slot[1] = {"ok": False, "error": "Host RPC channel closed", "errorCode": "rpc_closed"}
            slot[0].set()
        _exec_queue.put(None)
        if not done_already:
            os._exit(137)

def call_tool(name, args=None, /, _timeout=None, _retries=0, **kwargs):
    if args is None:
        payload = {}
    elif isinstance(args, dict):
        payload = dict(args)
    else:
        raise TypeError("call_tool args must be a dict")
    if kwargs:
        payload.update(kwargs)
    frame = {"type": "call", "name": str(name), "args": payload}
    if _timeout is not None:
        t = float(_timeout)
        frame["timeoutMs"] = int(t * 1000) if t <= 300 else int(t)
    if _retries:
        frame["retries"] = int(_retries)
    return _rpc_request(frame, tool_label=str(name))

def call_tools_parallel(calls, max_workers=8, return_errors=False):
    items = list(calls)
    if not items:
        return []
    def _run(item):
        try:
            if isinstance(item, dict):
                val = call_tool(
                    item["name"],
                    item.get("args") or item.get("arguments") or {},
                    _timeout=item.get("timeoutMs") or item.get("timeout"),
                    _retries=item.get("retries", 0),
                )
            elif isinstance(item, (list, tuple)):
                if len(item) == 1:
                    val = call_tool(item[0], {})
                else:
                    name, args = item[0], item[1]
                    val = call_tool(name, args)
            else:
                raise TypeError("Each call item must be (name, args_dict) or {'name': ..., 'args': ...}")
            return {"ok": True, "result": val} if return_errors else val
        except ToolError as e:
            if return_errors:
                return {"ok": False, "error": e.to_dict()["error"]}
            raise
    workers = max(1, min(int(max_workers), len(items), 16))
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as ex:
        return list(ex.map(_run, items))

def search_tools(query="", names=None, servers=None, read_only=False, detail="compact", limit=15, include_dependencies=None):
    frame = {
        "type": "inspect",
        "op": "search",
        "query": str(query or ""),
        "readOnly": bool(read_only),
        "detail": str(detail or "compact"),
        "limit": int(limit),
    }
    if names is not None:
        frame["names"] = [names] if isinstance(names, str) else list(names)
    if servers is not None:
        frame["servers"] = [servers] if isinstance(servers, str) else list(servers)
    if include_dependencies is not None:
        frame["includeDependencies"] = bool(include_dependencies)
    return _rpc_request(frame, tool_label="search_tools")

def describe_tool(name, include_dependencies=True, detail="compact"):
    names = [name] if isinstance(name, str) else list(name)
    frame = {
        "type": "inspect",
        "op": "describe",
        "names": names,
        "includeDependencies": bool(include_dependencies),
        "detail": str(detail or "compact"),
    }
    return _rpc_request(frame, tool_label="describe_tool")

def list_tools(server=None, read_only=False, limit=50):
    servers = [server] if isinstance(server, str) and server else (list(server) if server else None)
    return search_tools(query="", servers=servers, read_only=read_only, detail="summary", limit=limit)

def progress(message, current=None, total=None):
    frame = {"type": "progress", "message": str(message or "")}
    if current is not None:
        frame["current"] = int(current)
    if total is not None:
        frame["total"] = int(total)
    _send(frame)

def _resolve_emit_path(raw_path):
    text = str(raw_path)
    stripped = text.strip()
    if not stripped or "\x00" in text or stripped.startswith(("/", "\\")):
        return text
    try:
        cur_cwd = os.getcwd()
        if cur_cwd != _initial_cwd:
            rel_cwd = os.path.relpath(cur_cwd, _initial_cwd).replace("\\", "/")
            if rel_cwd and rel_cwd != ".":
                return f"{rel_cwd}/{stripped}"
    except Exception:
        pass
    return text

def show_image(path, caption=None):
    frame = {"type": "emit", "kind": "image", "path": _resolve_emit_path(path)}
    if caption is not None:
        frame["caption"] = str(caption)
    return _rpc_request(frame, tool_label="show_image")

def emit_file(path, caption=None):
    frame = {"type": "emit", "kind": "file", "path": _resolve_emit_path(path)}
    if caption is not None:
        frame["caption"] = str(caption)
    return _rpc_request(frame, tool_label="emit_file")

def stage_action(name, args=None, summary=""):
    if args is None:
        payload = {}
    elif isinstance(args, dict):
        payload = dict(args)
    else:
        raise TypeError("stage_action args must be a dict")
    return _rpc_request(
        {"type": "stage", "name": str(name), "args": payload, "summary": str(summary or "")},
        tool_label=str(name),
    )

def _make_tool_fn(tool_name):
    def _invoke(_args=None, /, _timeout=None, _retries=0, **kwargs):
        if _args is not None and not isinstance(_args, dict):
            raise TypeError(f"{tool_name} positional args must be a dict")
        payload = dict(_args) if isinstance(_args, dict) else {}
        payload.update(kwargs)
        return call_tool(tool_name, payload, _timeout=_timeout, _retries=_retries)
    def _schema(include_dependencies=True, detail="compact"):
        return describe_tool(tool_name, include_dependencies=include_dependencies, detail=detail)
    _invoke.__name__ = str(tool_name)
    _invoke.schema = _schema
    return _invoke

class _McpServerProxy:
    def __init__(self, server):
        self._server = server
    def __getattr__(self, tool_name):
        return _make_tool_fn(f"mcp__{self._server}__{tool_name}")

class _McpRootProxy:
    def __getattr__(self, server):
        return _McpServerProxy(server)

class _ToolsProxy:
    def __getattr__(self, tool_name):
        return _make_tool_fn(tool_name)

def _merge_staged_entry(src, dst, backup_dir):
    if (
        os.path.basename(src) == "bin"
        and os.path.isdir(src)
        and not os.path.islink(src)
        and os.path.isdir(dst)
        and not os.path.islink(dst)
    ):
        for child in os.listdir(src):
            c_src = os.path.join(src, child)
            c_dst = os.path.join(dst, child)
            if os.path.lexists(c_dst):
                if os.path.isdir(c_dst) and not os.path.islink(c_dst):
                    shutil.rmtree(c_dst)
                else:
                    os.unlink(c_dst)
            os.replace(c_src, c_dst)
        return
    if os.path.lexists(dst):
        os.replace(dst, os.path.join(backup_dir, os.path.basename(dst)))
    os.replace(src, dst)

def pip_install(*packages, upgrade=False, extra_args=None):
    pkgs = []
    for p in packages:
        if isinstance(p, (list, tuple)):
            pkgs.extend(str(x).strip() for x in p if str(x).strip())
        elif p is not None and str(p).strip():
            pkgs.append(str(p).strip())
    if not pkgs:
        raise ValueError("pip_install requires at least one package name")

    if importlib.util.find_spec("pip") is None:
        raise ToolError(
            "pip module is not available for the current python3 interpreter",
            code="pip_unavailable",
        )

    pkg_dir = os.environ.get("RIKKAHUB_PY_PACKAGES") or os.path.abspath(".py_packages")
    os.makedirs(pkg_dir, exist_ok=True)
    for entry in os.listdir(pkg_dir):
        if entry.startswith(".staging-"):
            shutil.rmtree(os.path.join(pkg_dir, entry), ignore_errors=True)

    staging = os.path.join(pkg_dir, f".staging-{os.getpid()}-{uuid.uuid4().hex[:8]}")
    backup_dir = os.path.join(staging, ".old")
    os.makedirs(backup_dir, exist_ok=True)

    proc_env = dict(os.environ)
    proc_env["PIP_BREAK_SYSTEM_PACKAGES"] = "1"
    proc_env["PIP_DISABLE_PIP_VERSION_CHECK"] = "1"
    proc_env["PIP_NO_CACHE_DIR"] = "1"

    cmd = [sys.executable, "-m", "pip", "install", "--no-cache-dir", "--target", staging]
    if upgrade:
        cmd.append("--upgrade")
    if extra_args:
        cmd.extend(str(a) for a in extra_args)
    cmd.extend(pkgs)

    try:
        proc = subprocess.run(cmd, env=proc_env, capture_output=True, text=True)
        if proc.returncode != 0:
            err_text = (proc.stderr or proc.stdout or f"pip exited with code {proc.returncode}").strip()
            if len(err_text) > 4000:
                err_text = err_text[-4000:]
            raise ToolError(
                f"pip_install({', '.join(pkgs)}) failed (exit {proc.returncode}): {err_text}",
                code="pip_install_failed",
            )
        for entry in os.listdir(staging):
            if entry == ".old":
                continue
            _merge_staged_entry(os.path.join(staging, entry), os.path.join(pkg_dir, entry), backup_dir)
    finally:
        shutil.rmtree(staging, ignore_errors=True)

    if pkg_dir not in sys.path:
        sys.path.append(pkg_dir)
    pkg_bin = os.path.join(pkg_dir, "bin")
    if os.path.isdir(pkg_bin):
        cur_path = os.environ.get("PATH", "")
        if pkg_bin not in cur_path.split(os.pathsep):
            os.environ["PATH"] = cur_path + os.pathsep + pkg_bin if cur_path else pkg_bin
    importlib.invalidate_caches()
    return {"ok": True, "packages": pkgs, "target": pkg_dir}

_DEFAULT_ARTIFACT_MAX_BYTES = 20 * 1024 * 1024

def _parse_expiry(raw):
    if raw is None or raw == "":
        return None
    if isinstance(raw, bool):
        raise ValueError("load_artifact: invalid expires_at value (boolean)")
    if isinstance(raw, (int, float)):
        val = float(raw)
        if not math.isfinite(val) or val <= 0:
            raise ValueError(f"load_artifact: invalid numeric expires_at '{raw}'")
        secs = val / 1000.0 if val >= 1e11 else val
        return datetime.datetime.fromtimestamp(secs, tz=datetime.timezone.utc)
    if not isinstance(raw, str):
        raise ValueError(f"load_artifact: unsupported expires_at type '{type(raw).__name__}'")
    text = raw.strip()
    if not text:
        return None
    if text.endswith("Z") or text.endswith("z"):
        text = text[:-1] + "+00:00"
    try:
        dt = datetime.datetime.fromisoformat(text)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=datetime.timezone.utc)
        return dt
    except Exception:
        try:
            val = float(text)
            if math.isfinite(val) and val > 0:
                secs = val / 1000.0 if val >= 1e11 else val
                return datetime.datetime.fromtimestamp(secs, tz=datetime.timezone.utc)
        except Exception:
            pass
        return None

def _decompress_bounded(raw_bytes, wbits, max_bytes):
    decompressor = zlib.decompressobj(wbits)
    out = decompressor.decompress(raw_bytes, max_bytes + 1)
    if len(out) > max_bytes or decompressor.unconsumed_tail:
        raise ToolError(
            f"load_artifact: decompressed payload exceeds limit ({max_bytes} bytes)",
            code="artifact_too_large",
        )
    tail = decompressor.flush()
    if len(out) + len(tail) > max_bytes:
        raise ToolError(
            f"load_artifact: decompressed payload exceeds limit ({max_bytes} bytes)",
            code="artifact_too_large",
        )
    return out + tail

def load_artifact(source, headers=None, timeout=30, as_text=False, max_bytes=_DEFAULT_ARTIFACT_MAX_BYTES):
    artifact = None
    url = None
    fmt = None
    expires_at = None
    if isinstance(source, str):
        url = source.strip()
    elif isinstance(source, dict):
        if isinstance(source.get("artifact"), dict):
            artifact = source["artifact"]
        else:
            artifact = source
        url = str(artifact.get("url") or "").strip()
        fmt = artifact.get("format")
        if "expires_at" in artifact and artifact["expires_at"] is not None:
            expires_at = artifact["expires_at"]
        elif "expiresAt" in artifact and artifact["expiresAt"] is not None:
            expires_at = artifact["expiresAt"]
    else:
        raise TypeError("load_artifact expects a URL string, an artifact dict, or a tool response dict containing 'artifact'")

    if not url:
        raise ValueError("load_artifact: artifact url is missing")
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme not in ("http", "https"):
        raise ValueError(f"load_artifact: unsupported URL scheme '{parsed.scheme}'")

    limit_bytes = int(max_bytes)
    if limit_bytes <= 0:
        raise ValueError("load_artifact: max_bytes must be positive")

    expiry_dt = _parse_expiry(expires_at)
    if expiry_dt is not None:
        now = datetime.datetime.now(datetime.timezone.utc)
        if now >= expiry_dt.astimezone(datetime.timezone.utc):
            local_str = expiry_dt.astimezone().strftime("%Y-%m-%d %H:%M")
            raise ToolError(
                f"Artifact expired at {local_str} ({expires_at}); re-run the source tool to obtain a fresh link.",
                code="artifact_expired",
            )

    req_headers = {"Accept-Encoding": "gzip, deflate", "User-Agent": "RikkaHub-CodeMode/1.0"}
    if isinstance(headers, dict):
        for k, v in headers.items():
            req_headers[str(k)] = str(v)

    req = urllib.request.Request(url, headers=req_headers, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=float(timeout)) as resp:
            content_len = resp.headers.get("Content-Length")
            if content_len:
                try:
                    if int(content_len) > limit_bytes:
                        raise ToolError(
                            f"load_artifact: response size {content_len} bytes exceeds limit ({limit_bytes} bytes)",
                            code="artifact_too_large",
                        )
                except ValueError:
                    pass
            chunks = []
            total_read = 0
            while True:
                chunk = resp.read(65536)
                if not chunk:
                    break
                total_read += len(chunk)
                if total_read > limit_bytes:
                    raise ToolError(
                        f"load_artifact: response exceeds limit ({limit_bytes} bytes)",
                        code="artifact_too_large",
                    )
                chunks.append(chunk)
            raw_bytes = b"".join(chunks)
            encoding = (resp.headers.get("Content-Encoding") or "").lower()
            content_type = (resp.headers.get("Content-Type") or "").lower()
    except ToolError:
        raise
    except urllib.error.HTTPError as e:
        body = ""
        try:
            body = e.read(500).decode("utf-8", errors="replace")
        except Exception:
            pass
        raise ToolError(f"load_artifact HTTP {e.code}: {body or e.reason}", code="http_error")
    except urllib.error.URLError as e:
        raise ToolError(f"load_artifact network error: {e.reason}", code="network_error")

    if "gzip" in encoding:
        try:
            raw_bytes = _decompress_bounded(raw_bytes, 16 + zlib.MAX_WBITS, limit_bytes)
        except ToolError:
            raise
        except Exception as e:
            raise ToolError(f"load_artifact failed to decompress gzip payload: {e}", code="decompress_error")
    elif "deflate" in encoding:
        try:
            raw_bytes = _decompress_bounded(raw_bytes, zlib.MAX_WBITS, limit_bytes)
        except ToolError:
            raise
        except zlib.error:
            try:
                raw_bytes = _decompress_bounded(raw_bytes, -zlib.MAX_WBITS, limit_bytes)
            except ToolError:
                raise
            except Exception as e:
                raise ToolError(f"load_artifact failed to decompress deflate payload: {e}", code="decompress_error")

    text = raw_bytes.decode("utf-8", errors="replace")
    if as_text:
        return text
    fmt_lower = str(fmt or "").lower()
    looks_json = fmt_lower == "json" or "json" in content_type or (text.lstrip().startswith(("{", "[")))
    if looks_json:
        try:
            return json.loads(text)
        except Exception:
            if fmt_lower == "json":
                raise
    return text

def _sample_large_value(value, depth=0):
    if depth >= 4:
        return repr(value)[:120]
    if isinstance(value, str) and len(value) > 1000:
        return value[:1000] + f"... [truncated {len(value) - 1000} chars]"
    if isinstance(value, list) and len(value) > 8:
        return {
            "_truncatedList": True,
            "totalCount": len(value),
            "sample": [_sample_large_value(x, depth + 1) for x in (value[:5] + value[-1:])],
        }
    if isinstance(value, dict):
        items = list(value.items())
        out = {str(k): _sample_large_value(v, depth + 1) for k, v in items[:40]}
        if len(items) > 40:
            out["_omittedKeys"] = len(items) - 40
        return out
    return value

def _serialize_result(value):
    if value is None:
        return None
    try:
        sanitized = _sanitize_json(value)
        encoded = json.dumps(sanitized, ensure_ascii=False, allow_nan=False)
        if len(encoded) > 65536:
            sampled = _sample_large_value(sanitized)
            sampled_encoded = json.dumps(sampled, ensure_ascii=False, allow_nan=False)
            if len(sampled_encoded) <= 65536:
                return json.loads(sampled_encoded)
            return encoded[:65536] + "... [result truncated]"
        return json.loads(encoded)
    except Exception:
        s = repr(value)
        return s[:65536] + ("... [result truncated]" if len(s) > 65536 else "")

def _reset_stdout():
    sys.stdout.flush()
    try:
        os.ftruncate(1, 0)
        os.lseek(1, 0, os.SEEK_SET)
    except OSError:
        pass
    if _out_reader is not None:
        try:
            _out_reader.seek(0)
        except OSError:
            pass

def _read_stdout(limit):
    sys.stdout.flush()
    if _out_reader is None:
        return ""
    _out_reader.seek(0)
    data = _out_reader.read(limit + 1)
    if len(data) > limit:
        return data[:limit] + "\n[stdout truncated]"
    return data

_MAX_VARIABLE_SUMMARY_ITEMS = 20
_MAX_VARIABLE_NAME_CHARS = 120
_MAX_VARIABLE_DESCRIPTOR_CHARS = 120

def _bounded_var_text(value, limit):
    try:
        text = str(value)
    except Exception:
        text = "unknown"
    if len(text) > limit:
        return text[:max(0, limit - 3)] + "..."
    return text

def _describe_variable(v):
    try:
        tname = type(v).__name__
    except Exception:
        tname = "object"
    try:
        shape = getattr(v, "shape", None)
    except Exception:
        shape = None
    if isinstance(shape, tuple):
        return _bounded_var_text(f"{tname}{shape}", _MAX_VARIABLE_DESCRIPTOR_CHARS)
    try:
        if isinstance(v, (list, tuple, set, dict)):
            return _bounded_var_text(f"{tname}[{len(v)}]", _MAX_VARIABLE_DESCRIPTOR_CHARS)
        if isinstance(v, str):
            return _bounded_var_text(f"str[{len(v)}]", _MAX_VARIABLE_DESCRIPTOR_CHARS)
    except Exception:
        pass
    return _bounded_var_text(tname, _MAX_VARIABLE_DESCRIPTOR_CHARS)

def _summarize_env_vars(env_dict, base_keys):
    summary = {}
    try:
        items = list(env_dict.items())
    except Exception:
        return summary
    for k, v in items:
        try:
            name = str(k)
        except Exception:
            continue
        if name.startswith("_") or name in base_keys:
            continue
        if isinstance(v, type(os)):
            continue
        key = _bounded_var_text(name, _MAX_VARIABLE_NAME_CHARS)
        if key in summary:
            continue
        summary[key] = _describe_variable(v)
        if len(summary) >= _MAX_VARIABLE_SUMMARY_ITEMS:
            break
    return summary

init_line = _rpc_in.readline()
if not init_line:
    sys.exit(1)
init_msg = json.loads(init_line)
persistent = bool(init_msg.get("persistent", False))

threading.Thread(target=_reader_loop, daemon=True).start()

env = {
    "__name__": "__main__",
    "call_tool": call_tool,
    "callTool": call_tool,
    "call_tools_parallel": call_tools_parallel,
    "callToolsParallel": call_tools_parallel,
    "search_tools": search_tools,
    "searchTools": search_tools,
    "describe_tool": describe_tool,
    "describeTool": describe_tool,
    "list_tools": list_tools,
    "listTools": list_tools,
    "progress": progress,
    "show_image": show_image,
    "showImage": show_image,
    "emit_file": emit_file,
    "emitFile": emit_file,
    "stage_action": stage_action,
    "stageAction": stage_action,
    "load_artifact": load_artifact,
    "loadArtifact": load_artifact,
    "pip_install": pip_install,
    "mcp": _McpRootProxy(),
    "tools": _ToolsProxy(),
    "ToolError": ToolError,
}

for _tname in (init_msg.get("builtinTools") or []):
    if (
        isinstance(_tname, str)
        and _tname.isidentifier()
        and not keyword.iskeyword(_tname)
        and _tname not in env
        and not hasattr(builtins, _tname)
    ):
        env[_tname] = _make_tool_fn(_tname)

_base_env_keys = set(env.keys())

def _assigns_top_level_name(node, target_name):
    # 仅检查模块顶层及控制流块内的赋值，不进入函数/类作用域，用于判断本轮是否显式重赋了 result（含驻留字面量）
    for child in ast.iter_child_nodes(node):
        if isinstance(child, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef, ast.Lambda)):
            continue
        if isinstance(child, ast.Name) and child.id == target_name and isinstance(child.ctx, ast.Store):
            return True
        if _assigns_top_level_name(child, target_name):
            return True
    return False

def _run_code_once(code_str, max_stdout, exec_id=None, include_vars=False):
    _reset_stdout()
    prev_result = env.get("result", _UNSET)
    try:
        tree = ast.parse(code_str, "<code_mode>", "exec")
        last_expr = None
        if tree.body and isinstance(tree.body[-1], ast.Expr):
            last_expr = ast.Expression(tree.body.pop().value)
        assigns_result = _assigns_top_level_name(tree, "result")
        exec(compile(tree, "<code_mode>", "exec"), env)
        if last_expr is not None:
            ret = eval(compile(last_expr, "<code_mode>", "eval"), env)
        else:
            cur_result = env.get("result", _UNSET)
            ret = cur_result if (cur_result is not _UNSET and (cur_result is not prev_result or assigns_result)) else None
        payload = {
            "type": "done",
            "ok": True,
            "stdout": _read_stdout(max_stdout),
            "result": _serialize_result(ret),
        }
        if exec_id is not None:
            payload["execId"] = exec_id
        if include_vars:
            payload["variables"] = _summarize_env_vars(env, _base_env_keys)
        _send(payload)
    except BaseException:
        payload = {
            "type": "done",
            "ok": False,
            "stdout": _read_stdout(max_stdout),
            "error": traceback.format_exc(),
        }
        if exec_id is not None:
            payload["execId"] = exec_id
        if include_vars:
            payload["variables"] = _summarize_env_vars(env, _base_env_keys)
        _send(payload)

if not persistent:
    code = init_msg.get("code", "")
    max_stdout = int(init_msg.get("maxStdoutChars", 65536))
    _run_code_once(code, max_stdout, exec_id=init_msg.get("execId"), include_vars=False)
    with _state_lock:
        _finished = True
else:
    if init_msg.get("code"):
        _run_code_once(
            init_msg.get("code", ""),
            int(init_msg.get("maxStdoutChars", 65536)),
            exec_id=init_msg.get("execId"),
            include_vars=True,
        )
    while True:
        exec_msg = _exec_queue.get()
        if exec_msg is None:
            break
        _run_code_once(
            exec_msg.get("code", ""),
            int(exec_msg.get("maxStdoutChars", 65536)),
            exec_id=exec_msg.get("execId"),
            include_vars=True,
        )
    with _state_lock:
        _finished = True
