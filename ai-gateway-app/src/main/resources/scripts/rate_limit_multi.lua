-- 双窗口协同原子限流 Lua 脚本（防止分钟超限时误扣小时额度）
-- KEYS[1]: 分钟窗口 key（如 rate_limit:{keyHash}:m:{minute}）
-- KEYS[2]: 小时窗口 key（如 rate_limit:{keyHash}:h:{hour}）
-- ARGV[1]: 分钟上限（rpmLimit）
-- ARGV[2]: 分钟窗口 TTL 秒数（60）
-- ARGV[3]: 小时上限（hourlyLimit）
-- ARGV[4]: 小时窗口 TTL 秒数（3600）
-- 返回: {allowed(1/0), minuteCount, hourCount}

local rpmLimit = tonumber(ARGV[1])
local rpmTtl = tonumber(ARGV[2])
local hourLimit = tonumber(ARGV[3])
local hourTtl = tonumber(ARGV[4])

local mCur = tonumber(redis.call('GET', KEYS[1]) or '0')
local hCur = tonumber(redis.call('GET', KEYS[2]) or '0')

if (rpmLimit > 0 and mCur >= rpmLimit) or (hourLimit > 0 and hCur >= hourLimit) then
    return {0, mCur, hCur}
end

local mNew = redis.call('INCR', KEYS[1])
if mNew == 1 then
    redis.call('EXPIRE', KEYS[1], rpmTtl)
end

local hNew = redis.call('INCR', KEYS[2])
if hNew == 1 then
    redis.call('EXPIRE', KEYS[2], hourTtl)
end

return {1, mNew, hNew}
