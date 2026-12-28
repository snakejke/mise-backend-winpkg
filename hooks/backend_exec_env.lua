local file = require("file")
local json = require("json")

-- Hot path: 100% pure Lua, zero subprocesses.
-- Reads mise-env.json written at install time.
function PLUGIN:BackendExecEnv(ctx)
    local manifest_path = file.join_path(ctx.install_path, "mise-env.json")
    local env_vars = {}

    if file.exists(manifest_path) then
        local data = json.decode(file.read(manifest_path))

        -- ctx.options.bin_dirs (comma-separated, relative to payload/) overrides
        -- the path_dirs baked at install time — mise caches BackendExecEnv per
        -- (version, options) set, so editing mise.toml takes effect without
        -- reinstalling the tool.
        local override_dirs = nil
        local bin_dirs_opt = ctx.options and ctx.options.bin_dirs
        if bin_dirs_opt and bin_dirs_opt ~= "" then
            override_dirs = {}
            for part in tostring(bin_dirs_opt):gmatch("[^,]+") do
                part = part:gsub("^%s+", ""):gsub("%s+$", "")
                if part ~= "" then
                    local rel = (part == ".") and "payload" or file.join_path("payload", part)
                    table.insert(override_dirs, rel)
                end
            end
            if #override_dirs == 0 then
                override_dirs = nil
            end
        end

        for _, rel in ipairs(override_dirs or data.path_dirs or {}) do
            local full = (rel == "." or rel == "") and ctx.install_path or file.join_path(ctx.install_path, rel)
            table.insert(env_vars, { key = "PATH", value = full })
        end

        -- Arbitrary env vars (MSVC: INCLUDE, LIB, VCToolsInstallDir, WindowsSdkDir...)
        -- item.relative_paths: array of relative paths joined with ";" into one
        -- string (Mise itself joins only PATH with ";").
        -- item.trailing_sep: append "\\" at the end (VCToolsInstallDir/WindowsSdkDir
        -- must end with a slash in the CMake/MSBuild ecosystem).
        for _, item in ipairs(data.env_vars or {}) do
            local val = item.value
            if item.relative_paths then
                local parts = {}
                for _, rp in ipairs(item.relative_paths) do
                    table.insert(parts, file.join_path(ctx.install_path, rp))
                end
                val = table.concat(parts, ";")
            elseif item.relative then
                val = file.join_path(ctx.install_path, val)
                if item.trailing_sep and not val:match("[\\/]$") then
                    val = val .. "\\"
                end
            end
            table.insert(env_vars, { key = item.key, value = val })
        end
    else
        -- Fallback so a non-standard install does not cache an empty PATH
        table.insert(env_vars, { key = "PATH", value = file.join_path(ctx.install_path, "payload") })
    end

    return { env_vars = env_vars }
end
