local cmd = require("cmd")
local file = require("file")
local json = require("json")
local log = require("log")

local M = {}

local function find_in_path(exe_name)
    local path_env = os.getenv("PATH") or os.getenv("Path") or ""
    for dir in path_env:gmatch("[^;]+") do
        dir = dir:gsub('^"', ""):gsub('"$', "")
        if dir ~= "" then
            local candidate = file.join_path(dir, exe_name)
            if file.exists(candidate) then
                return candidate
            end
        end
    end
    return nil
end

local function find_mise_bb()
    local roots = {}
    local mise_data = os.getenv("MISE_DATA_DIR")
    if mise_data and mise_data ~= "" then
        table.insert(roots, mise_data)
    end
    local local_app = os.getenv("LOCALAPPDATA")
    if local_app and local_app ~= "" then
        table.insert(roots, file.join_path(local_app, "mise"))
    end
    local home = os.getenv("USERPROFILE")
    if home and home ~= "" then
        table.insert(roots, file.join_path(home, ".local", "share", "mise"))
    end

    -- Newer mise names github-backend installs after the backend
    -- (github-babashka-babashka), older/core layouts use plain babashka.
    local dir_names = { "github-babashka-babashka", "babashka" }
    for _, root in ipairs(roots) do
        for _, dir_name in ipairs(dir_names) do
            local latest = file.join_path(root, "installs", dir_name, "latest", "bb.exe")
            if file.exists(latest) then
                return latest
            end
        end
    end

    -- Fallback: user pinned a concrete babashka version and never installed
    -- `latest`. Scan installs/<dir>/*/bb.exe. Per plugin-lua-modules docs,
    -- file.list returns full paths of immediate entries, sorted — but that
    -- sort is lexicographic ("1.9.0" > "1.13.233"), so compare the numeric
    -- components of the version directory names explicitly.
    local function version_key(path)
        local base = path:match("([^/\\]+)$") or path
        local key = {}
        for n in base:gmatch("%d+") do
            table.insert(key, tonumber(n))
        end
        return key
    end
    local function key_gt(a, b)
        for i = 1, math.max(#a, #b) do
            local av, bv = a[i] or 0, b[i] or 0
            if av ~= bv then
                return av > bv
            end
        end
        return false
    end
    for _, root in ipairs(roots) do
        for _, dir_name in ipairs(dir_names) do
            local versions_dir = file.join_path(root, "installs", dir_name)
            if file.exists(versions_dir) then
                local ok, entries = pcall(file.list, versions_dir)
                if ok then
                    local found, best_key = nil, nil
                    for _, entry in ipairs(entries) do
                        local candidate = file.join_path(entry, "bb.exe")
                        if file.exists(candidate) then
                            local k = version_key(entry)
                            if not found or key_gt(k, best_key) then
                                found, best_key = candidate, k
                            end
                        end
                    end
                    if found then
                        return found
                    end
                end
            end
        end
    end
    return nil
end

function M.resolve_bb()
    local override = os.getenv("WINPKG_BB")
    if override and override ~= "" and file.exists(override) then
        return override
    end

    local from_path = find_in_path("bb.exe")
    if from_path then
        return from_path
    end

    local from_mise = find_mise_bb()
    if from_mise then
        return from_mise
    end

    error("bb.exe (Babashka) not found. Install it first via: mise use -g babashka@latest")
end

function M.run(action, payload)
    if RUNTIME.osType ~= "windows" then
        error("winpkg backend is Windows-only")
    end

    local bb = M.resolve_bb()
    local bb_edn = file.join_path(RUNTIME.pluginDirPath, "bb.edn")

    payload.arch = (RUNTIME.archType == "arm64") and "arm64" or "x64"
    payload.plugin_dir = RUNTIME.pluginDirPath

    -- Progress goes through log.info (printed above mise's progress display);
    -- cmd.exec captures stdout and discards bb's stderr on success, so without
    -- this the install looks frozen behind the spinner. On failure cmd.exec
    -- raises with stderr included, which carries bb's [winpkg] log lines.
    local timeout = (action == "install") and 1800 or 600
    log.info(action, payload.tool or "", payload.version or "")

    local out = cmd.exec(
        string.format('"%s" --config "%s" -m winpkg.core %s', bb, bb_edn, action),
        {
            env = {
                WINPKG_CTX_JSON = json.encode(payload),
            },
            timeout = timeout,
        }
    )

    log.info(action, "done:", payload.tool or "")

    -- Take the last non-empty stdout line in case of unexpected noise
    local trimmed = out:gsub("%s+$", "")
    if trimmed == "" then
        return {}
    end
    local last_line = trimmed:match("([^\r\n]+)$") or trimmed
    return json.decode(last_line)
end

return M
