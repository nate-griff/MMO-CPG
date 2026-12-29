-- MMO CPG removal check: a throwaway test mod, not the adapter.
-- It answers one question: can a mod take an item out of the backpack, and does that reach the save?
--
--   Ctrl+F7  write down what the game offers for removing items (changes nothing)
--   Ctrl+F8  remove 1 of the test item from the backpack (at most 3 per game session)
--
-- It does nothing unless the game was started with -nobattleye and one player is in a world this PC runs.
-- UE4SS Lua, run on Windows or under Proton. The function name it calls was found in research probes of
-- https://github.com/WiseDragoon/Dune-Mods (MIT); no code is copied from there.

local SEP = package.config:sub(1, 1)
local HOME = os.getenv('LOCALAPPDATA') or '.'
local LOG = HOME .. SEP .. 'mmocpg-dune-removal.log'
local ITEM = HOME .. SEP .. 'mmocpg-dune-item.txt'

local PACKAGE = '/Script/DuneSandbox.'
local REMOVE = 'RemoveItemAmountFromBackpackByTemplateId'
local MAX_REMOVALS = 3

local removals, lastPress = 0, 0

local function log(text)
    print('[MmoCpgRemovalCheck] ' .. text .. '\n')
    local f = io.open(LOG, 'a')
    if f then
        f:write(os.date('%Y-%m-%d %H:%M:%S ') .. text .. '\n')
        f:close()
    end
end

-- Calling a method on a null object crashes the game and pcall cannot catch it, so check first.
local function valid(o)
    if o == nil then return false end
    local ok, v = pcall(function() return o:IsValid() end)
    return ok and v == true
end

-- Fails closed: anything unreadable counts as "BattlEye may be on".
-- The command line itself is never logged: it can hold sign-in tokens.
local function withoutBattlEye()
    local lib = StaticFindObject('/Script/Engine.Default__KismetSystemLibrary')
    if not valid(lib) then return false, 'the command line cannot be read' end
    local ok, line = pcall(function()
        local text = lib:GetCommandLine()
        if type(text) == 'string' then return text end
        return text:ToString()
    end)
    if not ok or type(line) ~= 'string' then return false, 'the command line cannot be read' end
    line = ' ' .. line:lower() .. ' '
    if line:find('[%s"]%-battleye[%s"=]') then return false, 'the game was started with -battleye' end
    if not line:find('[%s"]%-nobattleye[%s"=]') then return false, 'the game was not started with -nobattleye' end
    return true
end

-- The player's character, only when one player is in a world that this PC has authority over.
local function soloPawn()
    local pc = FindFirstOf('PlayerController')
    if not valid(pc) then return nil, 'no player yet' end
    local ok, pawn = pcall(function() return pc:K2_GetPawn() end)
    if not ok or not valid(pawn) then return nil, 'no character yet' end
    if not pawn:GetClass():GetFName():ToString():find('PlayerCharacter', 1, true) then
        return nil, 'not on foot with your character'
    end
    local counted, players = pcall(function() return #pc:GetWorld().GameState.PlayerArray end)
    if not counted then return nil, 'the player count cannot be read' end
    if players ~= 1 then return nil, 'there are ' .. tostring(players) .. ' players, so this is not single player' end
    local read, role = pcall(function() return pawn.Role end)
    if not read or role ~= 3 then return nil, 'this PC does not run the world' end
    return pawn
end

-- The properties of a function or struct, in order.
local function properties(object)
    local list = {}
    object:ForEachProperty(function(p)
        local entry = { name = p:GetFName():ToString(), kind = p:GetClass():GetFName():ToString() }
        if entry.kind == 'StructProperty' then
            local s = p:GetStruct()
            entry.struct = s:GetFName():ToString()
            entry.fields = {}
            s:ForEachProperty(function(q)
                entry.fields[#entry.fields + 1] = { name = q:GetFName():ToString(), kind = q:GetClass():GetFName():ToString() }
            end)
        end
        list[#list + 1] = entry
    end)
    return list
end

local function describe(list)
    local parts = {}
    for _, p in ipairs(list) do
        local text = p.name .. ':' .. p.kind
        if p.struct then
            local fields = {}
            for _, f in ipairs(p.fields) do fields[#fields + 1] = f.name .. ':' .. f.kind end
            text = text .. ' <' .. p.struct .. ' ' .. table.concat(fields, ', ') .. '>'
        end
        parts[#parts + 1] = text
    end
    return '(' .. table.concat(parts, '; ') .. ')'
end

local COUNTS = { IntProperty = true, Int64Property = true, UInt32Property = true, UInt64Property = true }

-- Arguments for "remove 1 of this item", or nil when the function does not look as expected.
-- It must take exactly one item id and one amount; flags and reasons are left at zero.
local function removeArguments(list, template)
    local args, n, ids, counts = {}, 0, 0, 0
    for _, p in ipairs(list) do
        if p.name ~= 'ReturnValue' then
            n = n + 1
            if p.kind == 'StructProperty' and #p.fields == 1 and p.fields[1].kind == 'NameProperty' then
                args[n] = { [p.fields[1].name] = FName(template) }
                ids = ids + 1
            elseif p.kind == 'NameProperty' then
                args[n] = FName(template)
                ids = ids + 1
            elseif COUNTS[p.kind] then
                args[n] = 1
                counts = counts + 1
            elseif p.kind == 'BoolProperty' then
                args[n] = false
            elseif p.kind == 'EnumProperty' or p.kind == 'ByteProperty' then
                args[n] = 0
            else
                return nil, 'unexpected parameter ' .. p.name .. ':' .. p.kind
            end
        end
    end
    if ids ~= 1 or counts ~= 1 then return nil, 'expected one item id and one amount' end
    return args, n
end

local function testItem()
    local f = io.open(ITEM, 'r')
    if not f then return nil, 'no test item picked: run check_save.py pick first' end
    local line = (f:read('l') or ''):match('^%s*([%w_]+)%s*$')
    f:close()
    if not line then return nil, 'the test item file is not one item id' end
    return line
end

local function findRemove()
    for _, class in ipairs({ 'DuneCharacter', 'DunePlayerCharacter' }) do
        local fn = StaticFindObject(PACKAGE .. class .. ':' .. REMOVE)
        if valid(fn) then return fn, class end
    end
    return nil
end

local WORDS = { 'remove', 'delete', 'consume', 'additem', 'giveitem', 'backpack' }

local function listFunctions(class)
    local c = StaticFindObject(PACKAGE .. class)
    if not valid(c) then
        log(class .. ': not found')
        return
    end
    local found = 0
    c:ForEachFunction(function(fn)
        local name = fn:GetFName():ToString()
        for _, word in ipairs(WORDS) do
            if name:lower():find(word, 1, true) then
                found = found + 1
                local ok, text = pcall(function() return describe(properties(fn)) end)
                log('  ' .. class .. ':' .. name .. ' ' .. (ok and text or '(parameters unreadable)'))
                return
            end
        end
    end)
    log(class .. ': ' .. found .. ' matching functions')
end

local function report()
    log('--- report (changes nothing) ---')
    local pawn, why = soloPawn()
    log(pawn and 'single player: yes' or ('single player: no, ' .. why))
    if not pawn then return end
    local fn, class = findRemove()
    log(fn and (class .. ':' .. REMOVE .. ' ' .. describe(properties(fn))) or (REMOVE .. ': not found'))
    for _, name in ipairs({ 'DuneCharacter', 'DunePlayerCharacter', 'DunePlayerController', 'InventoryCheatManager', 'DuneCheatManager' }) do
        listFunctions(name)
    end
    log('--- report done ---')
end

local function removeOne()
    if removals >= MAX_REMOVALS then return log('remove: stopped at ' .. MAX_REMOVALS .. ' for this session') end
    local pawn, why = soloPawn()
    if not pawn then return log('remove: refused, ' .. why) end
    local template, missing = testItem()
    if not template then return log('remove: ' .. missing) end
    local fn = findRemove()
    if not fn then return log('remove: ' .. REMOVE .. ' not found, nothing done') end
    local list = properties(fn)
    local args, n = removeArguments(list, template)
    if not args then return log('remove: nothing done, ' .. n .. ' ' .. describe(list)) end
    removals = removals + 1
    log('remove: asking the game to remove 1 ' .. template)
    local ok, result = pcall(function() return pawn[REMOVE](pawn, table.unpack(args, 1, n)) end)
    log(ok and ('remove: the call returned ' .. tostring(result)) or ('remove: the call failed: ' .. tostring(result)))
end

local function press(action)
    if os.time() - lastPress < 2 then return end
    lastPress = os.time()
    local ok, err = pcall(function()
        local clean, why = withoutBattlEye()
        if not clean then return log('refused: ' .. why) end
        action()
    end)
    if not ok then log('error: ' .. tostring(err)) end
end

-- This mod has no hooks, so queueing to the game thread from a key press is safe.
RegisterKeyBind(Key.F7, { ModifierKey.CONTROL }, function() ExecuteInGameThread(function() press(report) end) end)
RegisterKeyBind(Key.F8, { ModifierKey.CONTROL }, function() ExecuteInGameThread(function() press(removeOne) end) end)
log('loaded. Ctrl+F7 report, Ctrl+F8 remove 1 test item.')
