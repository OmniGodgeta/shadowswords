-- RetroVerse (RV-45): MAME computers on a phone pad.
-- 1) Optional autoload: types RV_TYPE after RV_DELAY frames and presses play
--    on every tape deck (MAME leaves tapes stopped).
-- 2) Pad -> keyboard: while a RetroPad button is held, the computer key that
--    the table names is held too (the computer has no joystick port).
local RV_TYPE  = RV_TYPE  or nil
local RV_DELAY = RV_DELAY or 150
-- RV-56: the app fast-forwards while this file says "1" (a tape is playing)
local RV_TAPEFILE = RV_TAPEFILE or nil
local tape_last = nil
local MAP = RV_MAP or {
  JOYCODE_1_HAT1UP = "KEYCODE_UP", JOYCODE_1_HAT1DOWN = "KEYCODE_DOWN",
  JOYCODE_1_HAT1LEFT = "KEYCODE_LEFT", JOYCODE_1_HAT1RIGHT = "KEYCODE_RIGHT",
  JOYCODE_1_BUTTON1 = "KEYCODE_SPACE", JOYCODE_1_BUTTON2 = "KEYCODE_ENTER",
  JOYCODE_1_BUTTON3 = "KEYCODE_Z", JOYCODE_1_BUTTON4 = "KEYCODE_X",
  JOYCODE_1_BUTTON5 = "KEYCODE_1", JOYCODE_1_BUTTON6 = "KEYCODE_2",
  JOYCODE_1_START = "KEYCODE_ENTER", JOYCODE_1_SELECT = "KEYCODE_ESC",
}
local input = manager.machine.input
local binds = nil
local function build()
  binds = {}
  local want = {}
  for joy, key in pairs(MAP) do want[key] = want[key] or {}; table.insert(want[key], joy) end
  for _, port in pairs(manager.machine.ioport.ports) do
    for _, field in pairs(port.fields) do
      local ok, seq = pcall(function() return field:input_seq("standard") end)
      if ok and seq then
        local toks = input:seq_to_tokens(seq)
        for key, joys in pairs(want) do
          if toks:find(key .. "%f[^%w_]") or toks == key then
            for _, joy in ipairs(joys) do
              table.insert(binds, { field = field, code = input:code_from_token(joy), on = false })
            end
          end
        end
      end
    end
  end
  print("rv-keys: " .. #binds .. " pad bindings")
end
local t = 0
emu.register_frame_done(function()
  t = t + 1
  if binds == nil then build() end
  if RV_TYPE and t == RV_DELAY then
    manager.machine.natkeyboard:post_coded(RV_TYPE)
    for _, c in pairs(manager.machine.cassettes) do c:play() end
  end
  if RV_TAPEFILE and t % 30 == 0 then
    local playing = false
    for _, c in pairs(manager.machine.cassettes) do
      local ok, on = pcall(function() return c.is_playing and c.motor_state end)
      if ok and on then playing = true end
    end
    if playing ~= tape_last then
      tape_last = playing
      pcall(function() local f = io.open(RV_TAPEFILE, "w"); f:write(playing and "1" or "0"); f:close() end)
    end
  end
  -- several pad buttons may drive one key: hold it while any of them is down
  local held = {}
  for _, b in ipairs(binds) do if input:code_pressed(b.code) then held[b.field] = true end end
  for _, b in ipairs(binds) do
    local on = held[b.field] == true
    if on ~= b.on then
      for _, o in ipairs(binds) do if o.field == b.field then o.on = on end end
      if on then b.field:set_value(1) else b.field:clear_value() end
    end
  end
end)
