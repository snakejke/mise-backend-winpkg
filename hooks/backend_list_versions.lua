local shim = require("bb_shim")

function PLUGIN:BackendListVersions(ctx)
    local res = shim.run("list-versions", {
        tool = ctx.tool,
    })
    return {
        versions = res.versions or {},
    }
end
