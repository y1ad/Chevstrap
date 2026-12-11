--[[
    Chevstrap RPC bridge

    Put this file in your executor's autoexec folder.
    It tells Chevstrap (running on this same phone) which game you are in, so Chevstrap can
    show the game name, creator and icon in your Discord activity.
    The data only goes to 127.0.0.1 (your own phone). Nothing is sent to the internet.
]]

local PORT = 38475
local INTERVAL = 15

local HttpService = game:GetService("HttpService")
local MarketplaceService = game:GetService("MarketplaceService")

if not game:IsLoaded() then
    game.Loaded:Wait()
end

local requestFn = (syn and syn.request)
    or (http and http.request)
    or http_request
    or request
    or (fluxus and fluxus.request)

if not requestFn then
    return
end

-- Do not start twice for the same server.
if getgenv then
    local env = getgenv()

    if game.JobId ~= "" and env.__ChevstrapRPC == game.JobId then
        return
    end

    env.__ChevstrapRPC = game.JobId
end

if game.PlaceId == 0 then
    return
end

local name = "Roblox"
local creator = ""

local ok, product = pcall(function()
    return MarketplaceService:GetProductInfo(game.PlaceId)
end)

if ok and type(product) == "table" then
    name = product.Name or name

    if type(product.Creator) == "table" then
        creator = product.Creator.Name or ""
    end
end

local function send()
    local body = HttpService:JSONEncode({
        placeId = game.PlaceId,
        universeId = game.GameId,
        jobId = game.JobId,
        name = name,
        creator = creator,
    })

    pcall(requestFn, {
        Url = "http://127.0.0.1:" .. PORT .. "/presence",
        Method = "POST",
        Headers = { ["Content-Type"] = "application/json" },
        Body = body,
    })
end

task.spawn(function()
    while true do
        send()
        task.wait(INTERVAL)
    end
end)
