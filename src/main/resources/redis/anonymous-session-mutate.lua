-- KEYS: hashed session, hashed legacy claim. No bearer is passed to this script.
-- ARGV: SAVE|IMPORT|BIND, token-free JSON or claimant, lifetime milliseconds.
local raw = redis.call('GET', KEYS[1])
local current = raw and cjson.decode(raw) or nil
if ARGV[1] == 'UPDATE' and not current then return nil end
local claim = redis.call('GET', KEYS[2])
local owner = claim
if not owner and current and current.boundUserId ~= cjson.null then
    owner = current.boundUserId
end
local next
if ARGV[1] == 'BIND' then
    if not current then return nil end
    next = current
    owner = owner or ARGV[2]
elseif ARGV[1] == 'IMPORT' and current then
    next = current
else
    next = cjson.decode(ARGV[2])
    if ARGV[1] ~= 'UPDATE' and not owner and next.boundUserId ~= cjson.null then owner = next.boundUserId end
end
next.token = cjson.null
next.boundUserId = owner or cjson.null
local encoded = cjson.encode(next)
redis.call('SET', KEYS[1], encoded, 'PX', ARGV[3])
if owner then redis.call('SET', KEYS[2], owner, 'PX', ARGV[3]) end
return encoded
