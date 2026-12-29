-- Runs the mod against a stand-in for UE4SS: lua5.4 test_mod.lua
-- It shows the guards and the call shape, not that the game behaves this way.
local here = arg[0]:match('^(.*)[/\\]') or '.'
local temp = os.tmpname()
os.remove(temp)
os.execute('mkdir "' .. temp .. '"')

local realGetenv = os.getenv
os.getenv = function(name) if name == 'LOCALAPPDATA' then return temp end return realGetenv(name) end
local clock = 1000
os.time = function() clock = clock + 5 return clock end

local game
local function object(extra)
    extra.IsValid = function() return true end
    return extra
end
local function name(text) return { ToString = function() return text end } end
local function property(n, kind, struct)
    return {
        GetFName = function() return name(n) end,
        GetClass = function() return { GetFName = function() return name(kind) end } end,
        GetStruct = function() return struct end,
    }
end
local function struct(n, fields)
    return {
        GetFName = function() return name(n) end,
        ForEachProperty = function(_, fn) for _, f in ipairs(fields) do fn(f) end end,
    }
end

function FName(text) return 'FName:' .. text end
Key = { F7 = 7, F8 = 8 }
ModifierKey = { CONTROL = 1 }
local keys = {}
function RegisterKeyBind(key, _, fn) keys[key] = fn end
function ExecuteInGameThread(fn) fn() end
local realPrint = print
print = function() end

function StaticFindObject(path)
    if path == '/Script/Engine.Default__KismetSystemLibrary' then
        return object({ GetCommandLine = function() return name(game.commandLine) end })
    end
    if path == '/Script/DuneSandbox.DuneCharacter:RemoveItemAmountFromBackpackByTemplateId' and game.params then
        return object({ ForEachProperty = function(_, fn) for _, p in ipairs(game.params) do fn(p) end end })
    end
    return nil
end

function FindFirstOf()
    local pawn = object({
        Role = game.role,
        GetClass = function() return { GetFName = function() return name('BP_DunePlayerCharacter_C') end } end,
        RemoveItemAmountFromBackpackByTemplateId = function(_, id, amount) game.calls[#game.calls + 1] = { id, amount } return true end,
    })
    local players = {}
    for i = 1, game.players do players[i] = i end
    return object({
        K2_GetPawn = function() return pawn end,
        GetWorld = function() return { GameState = { PlayerArray = players } } end,
    })
end

local goodParams = {
    property('TemplateId', 'StructProperty', struct('ItemTemplateID', { property('Name', 'NameProperty') })),
    property('Amount', 'IntProperty'),
    property('ReturnValue', 'BoolProperty'),
}

local function read(path)
    local f = io.open(path, 'r')
    if not f then return '' end
    local text = f:read('a')
    f:close()
    return text
end

local function run(setup, presses)
    game = { commandLine = 'DuneSandbox -nobattleye', players = 1, role = 3, params = goodParams, calls = {} }
    for k, v in pairs(setup) do game[k] = v end
    if game.params == false then game.params = nil end
    os.remove(temp .. package.config:sub(1, 1) .. 'mmocpg-dune-removal.log')
    local item = io.open(temp .. package.config:sub(1, 1) .. 'mmocpg-dune-item.txt', 'w')
    item:write('CopperOre\n')
    item:close()
    dofile(here .. '/MmoCpgRemovalCheck/Scripts/main.lua')
    for _ = 1, presses or 1 do keys[Key.F8]() end
    return game.calls, read(temp .. package.config:sub(1, 1) .. 'mmocpg-dune-removal.log')
end

local calls, text = run({})
assert(#calls == 1, text)
assert(calls[1][1].Name == 'FName:CopperOre' and calls[1][2] == 1)

for _, case in ipairs({
    { { commandLine = 'DuneSandbox -battleye' }, 'started with -battleye' },
    { { commandLine = 'DuneSandbox -nobattleye -battleye' }, 'started with -battleye' },
    { { commandLine = 'DuneSandbox' }, 'not started with -nobattleye' },
    { { players = 2 }, 'not single player' },
    { { role = 2 }, 'does not run the world' },
    { { params = false }, 'not found' },
    { { params = { property('Item', 'ObjectProperty'), property('Amount', 'IntProperty') } }, 'unexpected parameter' },
    { { params = { property('Amount', 'IntProperty') } }, 'expected one item id' },
}) do
    calls, text = run(case[1])
    assert(#calls == 0, case[2])
    assert(text:find(case[2], 1, true), case[2] .. ' not in: ' .. text)
    assert(not text:find('DuneSandbox', 1, true), 'the command line was logged')
end

calls = run({}, 5)
assert(#calls == 3, 'removals are capped at 3')

realPrint('mod checks passed')
