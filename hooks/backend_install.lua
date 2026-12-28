local shim = require("bb_shim")

function PLUGIN:BackendInstall(ctx)
    shim.run("install", {
        tool = ctx.tool,
        version = ctx.version,
        install_path = ctx.install_path,
        download_path = ctx.download_path,
        options = ctx.options or {},
    })
    return {}
end
