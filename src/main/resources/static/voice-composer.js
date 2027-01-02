/* DeenWallet Transfer - WhatsApp-style message box and voice notes (used by the customer app and the admin app for support tickets). */
(function () {
    'use strict';
    var MAX_MS = 180000;           // a voice note can be 3 minutes at most
    var HOLD_CANCEL = 90, HOLD_LOCK = 70;   // finger travel (px) that cancels (left) or locks (up)
    var MAX_PHOTOS = 3;
    var EMO = [
        ['Smileys', '😀 😃 😄 😁 😆 😅 😂 🤣 😊 😇 🙂 🙃 😉 😌 😍 🥰 😘 😗 😙 😚 😋 😛 😜 🤪 😝 🤑 🤗 🤭 🤫 🤔 🤐 😐 😑 😶 😏 😒 🙄 😬 😮‍💨 🤥 😔 😪 🤤 😴 😷 🤒 🤕 🤢 🤮 🥵 🥶 😵 🤯 🤠 🥳 😎 🤓 🧐 😕 😟 🙁 😮 😯 😲 😳 🥺 😦 😧 😨 😰 😥 😢 😭 😱 😖 😣 😞 😓 😩 😫 🥱 😤 😡 😠 🤬 😈 👿 💀 💩 🤡 👻 👽 🤖'.split(' ')],
        ['People', '👋 🤚 🖐️ ✋ 🖖 👌 🤌 🤏 ✌️ 🤞 🤟 🤘 🤙 👈 👉 👆 👇 ☝️ 👍 👎 ✊ 👊 🤛 🤜 👏 🙌 👐 🤲 🤝 🙏 ✍️ 💅 💪 🦾 👀 👁️ 👅 👄 🧠 👶 🧒 👦 👧 🧑 👨 👩 🧔 👴 👵 🙍 🙎 🙅 🙆 💁 🙋 🙇 🤦 🤷 👮 💂 👷 🤴 👸 🤵 👰 🤰 🤱 🎅 🤶 🏃 🚶 💃 🕺'.split(' ')],
        ['Animals', '🐶 🐱 🐭 🐹 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐷 🐸 🐵 🙈 🙉 🙊 🐔 🐧 🐦 🐤 🦆 🦅 🦉 🦇 🐺 🐗 🐴 🦄 🐝 🐛 🦋 🐌 🐞 🐜 🐢 🐍 🦎 🐙 🦑 🦀 🐠 🐟 🐬 🐳 🐋 🦈 🐊 🐅 🐆 🦓 🐘 🦏 🐪 🐫 🦒 🐃 🐂 🐄 🐎 🐖 🐏 🐑 🐐 🌵 🎄 🌲 🌳 🌴 🌱 🌿 ☘️ 🍀 🍁 🍂 🍃 🌹 🌺 🌸 🌼 🌻 🌞 🌙 ⭐ 🌟 ⛅ 🌈 ☔ ❄️'.split(' ')],
        ['Food', '🍏 🍎 🍐 🍊 🍋 🍌 🍉 🍇 🍓 🍈 🍒 🍑 🥭 🍍 🥥 🥝 🍅 🥑 🍆 🥔 🥕 🌽 🌶️ 🥒 🥬 🧄 🧅 🍄 🥜 🍞 🥐 🥖 🧀 🥚 🍳 🥞 🥓 🍗 🍖 🌭 🍔 🍟 🍕 🥪 🌮 🌯 🥗 🍝 🍜 🍲 🍛 🍣 🍱 🥟 🍤 🍙 🍚 🍘 🍥 🍦 🍧 🍨 🍩 🍪 🎂 🍰 🧁 🍫 🍬 🍭 ☕ 🍵 🥤 🍺 🍷 🥂 🍾 🥛 💧'.split(' ')],
        ['Activities', '⚽ 🏀 🏈 ⚾ 🥎 🎾 🏐 🏉 🎱 🏓 🏸 🥅 🏒 🏏 ⛳ 🏹 🎣 🥊 🥋 ⛸️ 🎿 🏂 🏋️ 🤸 🏆 🥇 🥈 🥉 🏅 🎖️ 🎫 🎭 🎨 🎬 🎤 🎧 🎼 🎹 🥁 🎷 🎺 🎸 🎻 🎲 🎯 🎳 🎮 🎰 🧩 🎉 🎊 🎈 🎁 🎀'.split(' ')],
        ['Travel', '🚗 🚕 🚙 🚌 🚎 🏎️ 🚓 🚑 🚒 🚚 🚜 🏍️ 🛵 🚲 🛴 🚂 🚆 🚇 🚊 ✈️ 🛫 🛬 🚀 🛸 🚁 ⛵ 🚤 🛳️ ⚓ 🚧 ⛽ 🚦 🗺️ 🗽 🗼 🏰 🏯 🏟️ 🎡 🎢 ⛲ ⛺ 🏠 🏡 🏢 🏥 🏦 🏨 🏪 🏫 🏭 ⛪ 🕌 🕋 ⛩️ 🌍 🌎 🌏 🌋 🏔️ 🏖️ 🏝️ 🌅 🌄 🌃 🌆'.split(' ')],
        ['Objects', '⌚ 📱 💻 ⌨️ 🖥️ 🖨️ 🖱️ 💽 💾 📷 📸 📹 🎥 📞 ☎️ 📺 📻 🎙️ ⏰ ⏳ 🔋 🔌 💡 🔦 💰 💴 💵 💶 💷 💳 🧾 💎 ⚖️ 🔧 🔨 ⚙️ 🔒 🔓 🔑 🗝️ 🛡️ 📦 📫 📬 ✉️ 📧 📝 📁 📂 📅 📆 📈 📉 📊 📋 📌 📍 📎 ✂️ 📖 📚 🔍 🔎 🕯️ 🧹 🧺 🛒 🚪 🛏️ 🧴 💊 💉'.split(' ')],
        ['Symbols', '❤️ 🧡 💛 💚 💙 💜 🖤 🤍 🤎 💔 ❣️ 💕 💞 💓 💗 💖 💘 💝 ☮️ ✝️ ☪️ 🕉️ ☸️ ✡️ 🔯 ♈ ✅ ☑️ ✔️ ❌ ❎ ➕ ➖ ➗ ✖️ ♾️ ‼️ ⁉️ ❓ ❔ ❕ ❗ 〰️ ⚠️ 🚫 ⛔ 📵 🔞 ♻️ 🔰 ⭕ 💯 🔥 ✨ 💫 💥 💢 💦 💤 🆗 🆕 🆓 🆙 🔝 🔜 🔙 ▶️ ⏸️ ⏹️ ⏺️ ⏩ ⏪ 🔔 🔕 🏁 🚩'.split(' ')]
    ];
    var EMO_TABS = '😀 👍 🐶 🍔 ⚽ 🚗 💡 ❤️'.split(' ');
    var lastKb = 0, maxInner = window.innerHeight || 0;
    window.addEventListener('resize', function () {
        var h = window.innerHeight || 0; if (h > maxInner) maxInner = h;
        if (maxInner - h > 150) lastKb = maxInner - h;
    });
    var emoComposers = [];
    // Words people type to find an emoji (the picture on the left of each item). Anything not listed is still found by its section name.
    var EMO_KW = {};
    ('😀 grin happy smile|😃 smile happy joy|😄 smile happy laugh|😁 grin teeth happy|😆 laugh lol haha|😅 sweat relief nervous|😂 laugh lol tears funny haha|🤣 rofl laugh funny lol|😊 blush smile happy|😇 angel halo innocent|🙂 smile slight|🙃 upside silly|😉 wink|😌 relieved calm|😍 love heart eyes|🥰 love hearts adore|😘 kiss love|😗 kiss|😋 yum tasty delicious|😛 tongue|😜 wink tongue crazy|🤪 crazy wild zany|🤑 money rich|🤗 hug thanks|🤭 oops giggle|🤫 shh quiet secret|🤔 think thinking hmm question|😐 neutral|😑 blank|😶 silent|😏 smirk|😒 unamused annoyed|🙄 eyeroll roll eyes|😬 grimace awkward|😮 surprised wow open mouth|😯 hushed|😲 shocked astonished|😳 flushed embarrassed|🥺 please beg pleading|😢 cry sad tear|😭 cry sob sad|😤 angry huff|😠 angry mad|😡 angry rage red|🤬 swear curse angry|😱 scream scared fear shock|😨 fear scared|😰 anxious worried sweat|😥 sad relieved|😓 sweat tired|😩 weary tired|😫 tired|🥱 yawn sleepy bored|😴 sleep sleeping zzz|🤤 drool|😷 mask sick ill|🤒 sick fever thermometer|🤕 hurt injured bandage|🤢 nauseated sick|🤮 vomit sick|🥵 hot|🥶 cold freezing|🥴 dizzy woozy|😵 dizzy|🤯 mind blown|🤠 cowboy|🥳 party celebrate birthday|😎 cool sunglasses|🤓 nerd|🧐 monocle|😕 confused|😟 worried|🙁 frown sad|☹️ frown sad|😔 sad pensive|😞 disappointed sad|😖 confounded|😣 persevere|😈 devil evil|👿 angry devil|💀 skull dead|💩 poop|🤡 clown|👻 ghost|👽 alien|🤖 robot|🙈 monkey see no evil|🙉 monkey hear|🙊 monkey speak|👋 wave hello hi bye|✋ hand stop high five|👌 ok perfect|✌️ peace victory|🤞 fingers crossed luck|🤟 love you|🤘 rock|🤙 call me|👈 left point|👉 right point|👆 up point|👇 down point|☝️ one up point|👍 thumbs up yes good like ok|👎 thumbs down no bad dislike|✊ fist|👊 punch fist bump|👏 clap applause bravo|🙌 celebrate praise hooray|🤲 palms|🤝 handshake deal agreement|🙏 pray please thanks thank you|💪 strong muscle flex|👀 eyes look|👁️ eye|👂 ear listen|👃 nose|👄 mouth lips|💋 kiss lips|👶 baby|👦 boy|👧 girl|👨 man|👩 woman|👴 old man|👵 old woman|👮 police officer|🕵️ detective|💂 guard|👷 worker builder|🤴 prince|👸 princess|🎅 santa|🧑‍💻 developer technologist computer|👨‍💻 developer man computer|👩‍💻 developer woman computer|🤷 shrug dont know|🤦 facepalm|🙋 raise hand question|💁 information help|🙅 no gesture|🙆 ok gesture|🙇 bow sorry thank|🐶 dog puppy|🐱 cat kitten|🐭 mouse|🐹 hamster|🐰 rabbit bunny|🦊 fox|🐻 bear|🐼 panda|🐯 tiger|🦁 lion|🐮 cow|🐷 pig|🐸 frog|🐵 monkey|🐔 chicken|🐧 penguin|🐦 bird|🦅 eagle|🦉 owl|🐴 horse|🦄 unicorn|🐝 bee|🦋 butterfly|🐌 snail|🐢 turtle|🐍 snake|🐙 octopus|🐠 fish|🐬 dolphin|🐳 whale|🦈 shark|🐘 elephant|🦒 giraffe|🐑 sheep|🐐 goat|🌸 flower blossom|🌹 rose flower|🌻 sunflower|🌷 tulip|🌳 tree|🌴 palm tree|🌵 cactus|🍀 clover luck|🍁 leaf maple|🌍 earth world africa|🌙 moon night|⭐ star|🌟 star shine|⚡ lightning bolt|🔥 fire hot lit|🌈 rainbow|☀️ sun sunny|☁️ cloud|🌧️ rain|❄️ snow cold|💧 water drop|🌊 wave sea ocean|🍎 apple red|🍌 banana|🍉 watermelon|🍇 grapes|🍓 strawberry|🍊 orange|🍋 lemon|🍍 pineapple|🥭 mango|🥥 coconut|🍅 tomato|🥕 carrot|🌽 corn|🍞 bread|🧀 cheese|🥚 egg|🍳 cooking egg|🍗 chicken leg meat|🥩 steak meat|🍔 burger hamburger|🍟 fries|🍕 pizza|🌭 hotdog|🌮 taco|🍜 noodles ramen|🍝 spaghetti pasta|🍚 rice|🍛 curry rice|🍣 sushi|🍦 ice cream|🍰 cake|🎂 birthday cake|🍪 cookie|🍫 chocolate|🍬 candy sweet|🍩 donut|☕ coffee tea hot drink|🍵 tea|🍺 beer|🍷 wine|🥤 soda drink|🧃 juice|💧 water|⚽ soccer football|🏀 basketball|🏈 american football|🎾 tennis|🏐 volleyball|🎱 pool|🏓 ping pong|🥊 boxing|🏆 trophy winner champion|🥇 gold first medal|🥈 silver second|🥉 bronze third|🎮 game video console|🎯 target dart goal|🎲 dice game|🎭 theatre drama|🎨 art paint|🎬 movie film|🎤 microphone sing|🎧 headphones music|🎵 music note|🎶 music notes|🎸 guitar|🥁 drum|🎹 piano|🚗 car|🚕 taxi|🚌 bus|🚑 ambulance|🚒 fire truck|🚓 police car|🚚 truck|🏍️ motorcycle bike|🚲 bicycle bike|🚂 train|✈️ plane airplane flight|🚀 rocket launch|🚢 ship boat|⛵ sailboat|🚁 helicopter|🏠 house home|🏢 office building|🏥 hospital|🏦 bank|🏫 school|🕌 mosque|⛪ church|🗽 statue liberty|🌅 sunrise|🌃 night city|⌚ watch|📱 phone mobile|💻 laptop computer|🖥️ desktop computer|📷 camera|📹 video camera|📞 telephone call|📺 tv television|⏰ alarm clock time|⏳ hourglass wait|🔋 battery|🔌 plug|💡 idea light bulb|🔦 flashlight|💰 money bag cash|💵 dollar money cash|💳 card credit payment|🧾 receipt|💎 diamond gem|🔧 wrench tool fix|🔨 hammer tool|⚙️ gear settings|🔒 lock secure|🔓 unlock|🔑 key|📦 package box parcel|📧 email mail|✉️ envelope mail letter|📩 email received|📨 incoming mail|📝 note memo write|📄 document page|📎 paperclip attach|📌 pin|🔍 search magnify|🔔 bell notification|🔕 mute bell|📢 announcement loudspeaker|🎁 gift present|🎈 balloon|🎉 party celebrate congratulations tada|🎊 confetti celebrate|🧹 broom clean|🛒 cart shopping|❤️ love red heart|🧡 orange heart|💛 yellow heart|💚 green heart|💙 blue heart|💜 purple heart|🖤 black heart|🤍 white heart|💔 broken heart|💕 two hearts love|💖 sparkling heart|💯 hundred perfect score|✅ check done yes correct|✔️ check tick|❌ cross wrong no|❎ cross no|⚠️ warning caution|🚫 forbidden no|⛔ stop no entry|❓ question|❗ exclamation important|‼️ double exclamation|➕ plus add|➖ minus|➡️ right arrow|⬅️ left arrow|⬆️ up arrow|⬇️ down arrow|🔄 refresh reload sync|🔁 repeat|🆗 ok|🆕 new|🆓 free|🔴 red circle|🟢 green circle|🔵 blue circle|🟡 yellow circle|✨ sparkles shine new|💥 boom collision|💫 dizzy star|💬 speech chat message|💭 thought bubble|🗨️ speech|♻️ recycle|™️ trademark|©️ copyright|®️ registered').split('|').forEach(function (x) {
        var i = x.indexOf(' '); if (i > 0) EMO_KW[x.slice(0, i).replace(/\uFE0F/g, '')] = x.slice(i + 1);
    });
    var RECENT_KEY = 'dw_emoji_recent';
    function readRecent() { try { var a = JSON.parse(localStorage.getItem(RECENT_KEY) || '[]'); return Array.isArray(a) ? a.filter(function (x) { return typeof x === 'string'; }).slice(0, 24) : []; } catch (e) { return []; } }
    function saveRecent(e) {
        try {
            var a = readRecent().filter(function (x) { return x !== e; }); a.unshift(e);
            localStorage.setItem(RECENT_KEY, JSON.stringify(a.slice(0, 24)));
        } catch (x) { /* private mode: recents are simply not kept */ }
    }

    var ICON = {
        smile: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="9.2" fill="none" stroke="currentColor" stroke-width="1.9"/><circle cx="9" cy="10" r="1.2" fill="currentColor"/><circle cx="15" cy="10" r="1.2" fill="currentColor"/><path d="M7.8 14c1 1.8 2.5 2.7 4.2 2.7s3.2-.9 4.2-2.7" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/></svg>',
        kbd: '<svg viewBox="0 0 24 24"><rect x="2.5" y="6" width="19" height="12" rx="2.2" fill="none" stroke="currentColor" stroke-width="1.7"/><path d="M6 10h.01M9.5 10h.01M13 10h.01M16.5 10h.01M6 13.5h.01M18 13.5h.01M9 14.5h6" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/></svg>',
        clip: '<svg viewBox="0 0 24 24"><path d="M16.5 6.5v9a4.5 4.5 0 0 1-9 0V6a3 3 0 0 1 6 0v9a1.5 1.5 0 0 1-3 0V7.5" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"/></svg>',
        cam: '<svg viewBox="0 0 24 24"><path d="M4 8h3l1.5-2h7L17 8h3v11H4z" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linejoin="round"/><circle cx="12" cy="13.5" r="3.4" fill="none" stroke="currentColor" stroke-width="1.9"/></svg>',
        mic: '<svg viewBox="0 0 24 24"><rect x="9" y="3" width="6" height="11" rx="3" fill="currentColor"/><path d="M5.5 11.5a6.5 6.5 0 0 0 13 0M12 18v3" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg>',
        send: '<svg viewBox="0 0 24 24"><path d="M3.5 20.5 21 12 3.5 3.5l.1 6.6L14 12l-10.4 1.9z" fill="currentColor"/></svg>',
        trash: '<svg viewBox="0 0 24 24"><path d="M5 7h14M10 7V4.5h4V7M7 7l.8 12.5h8.4L17 7M10.2 10.5v6M13.8 10.5v6" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"/></svg>',
        play: '<svg viewBox="0 0 24 24"><path d="M8 5.2v13.6L19 12z" fill="currentColor"/></svg>',
        pause: '<svg viewBox="0 0 24 24"><path d="M7 5h3.6v14H7zM13.4 5H17v14h-3.6z" fill="currentColor"/></svg>',
        lock: '<svg viewBox="0 0 24 24"><rect x="5.5" y="10.5" width="13" height="9.5" rx="2.2" fill="currentColor"/><path d="M8.5 10.5V8a3.5 3.5 0 0 1 7 0v2.5" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg>',
        chev: '<svg viewBox="0 0 24 24"><path d="m6 15 6-6 6 6" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/></svg>'
    };
    var css = [
        '.dwc,.dwc-row,.dwc-pill,.dwc-pics{flex-shrink:0;}',
        '.dwc{position:relative;margin-top:12px;font-family:inherit;--dwc-pill:#202c33;--dwc-text:#e9edef;--dwc-hint:#8696a0;--dwc-fab:#1fa855;--dwc-pop:#233138;}',
        '.dwc.dwc-light{--dwc-pill:#eef2f4;--dwc-text:#12242b;--dwc-hint:#667781;--dwc-pop:#fff;}',
        '.dwc-pics{display:flex;flex-wrap:wrap;gap:8px;margin:0 0 8px;}',
        '.dwc-pics:empty{display:none;}',
        '.dwc-thumb{position:relative;width:56px;height:56px;border-radius:10px;overflow:hidden;border:1px solid rgba(127,127,127,.35);}',
        '.dwc-thumb img{width:100%;height:100%;object-fit:cover;display:block;}',
        '.dwc-thumb button{position:absolute;top:2px;right:2px;width:18px;height:18px;padding:0;border:0;border-radius:50%;background:rgba(0,0,0,.65);color:#fff;font-size:11px;line-height:18px;cursor:pointer;}',
        '.dwc-row{display:flex;align-items:flex-end;gap:8px;}',
        '.dwc-pill{flex:1;min-width:0;display:flex;align-items:flex-end;background:var(--dwc-pill);border-radius:26px;padding:4px 6px;min-height:46px;box-sizing:border-box;}',
        '.dwc-ic{flex:0 0 auto;width:38px;height:38px;margin:0;padding:0;border:0;border-radius:50%;background:transparent;color:var(--dwc-hint);display:flex;align-items:center;justify-content:center;cursor:pointer;}',
        '.dwc-ic svg{width:25px;height:25px;display:block;}',
        '.dwc-ic:disabled{opacity:.45;}',
        '.dwc .dwc-text{flex:1;min-width:0;display:block;width:auto;border:0 !important;outline:0;box-shadow:none !important;resize:none;background:transparent !important;color:var(--dwc-text);font:inherit;font-size:16px;line-height:22px;height:38px;min-height:38px !important;max-height:110px;padding:8px 4px !important;margin:0;box-sizing:border-box;overflow-y:auto;}',
        '.dwc-text::placeholder{color:var(--dwc-hint);}',
        '.dwc-fab{flex:0 0 auto;width:48px;height:48px;margin:0;padding:0;border:0;border-radius:50%;background:var(--dwc-fab);color:#0b1d14;display:flex;align-items:center;justify-content:center;cursor:pointer;box-shadow:0 2px 6px rgba(0,0,0,.25);}',
        '.dwc-fab svg{width:25px;height:25px;display:block;}',
        '.dwc-fab:disabled{opacity:.55;}',
        '.dwc-ep{display:none;margin-top:8px;background:var(--dwc-pill);border-radius:18px;overflow:hidden;flex-direction:column;}',
        '.dwc.emo .dwc-ep,.dwc.emo-hold .dwc-ep{display:flex;}',
        '.dwc-eg{position:relative;flex:1;min-height:0;overflow-y:auto;-webkit-overflow-scrolling:touch;display:grid;grid-template-columns:repeat(8,1fr);gap:2px;padding:6px;align-content:start;}',
        '.dwc-eg button{border:0;background:transparent;font-size:26px;line-height:1;padding:7px 0;border-radius:10px;cursor:pointer;}',
        '.dwc-eg button:active{background:rgba(127,127,127,.25);}',
        '.dwc-eh{grid-column:1/-1;font-size:12.5px;font-weight:700;color:var(--dwc-hint);padding:8px 4px 2px;}',
        '.dwc-et{flex:0 0 auto;display:flex;align-items:center;gap:2px;padding:4px 6px;border-top:1px solid rgba(127,127,127,.25);}',
        '.dwc-et button{flex:1;border:0;background:transparent;font-size:19px;line-height:1;padding:7px 0;border-radius:10px;opacity:.55;cursor:pointer;}',
        '.dwc-et button.on{opacity:1;background:rgba(127,127,127,.22);}',
        '.dwc-et .dwc-bs{flex:0 0 auto;width:46px;color:var(--dwc-text);opacity:.85;font-size:20px;}',
        '.dwc-et svg{width:20px;height:20px;display:block;margin:0 auto;}',
        '.dwc-er{display:contents;}',
        '.dwc-en{grid-column:1/-1;font-size:13px;color:var(--dwc-hint);padding:6px 4px 10px;}',
        '.dwc-es{flex:0 0 auto;padding:8px 8px 2px;}',
        '.dwc .dwc-sq{display:block;width:100%;box-sizing:border-box;border:0 !important;outline:0;box-shadow:none !important;background:rgba(127,127,127,.2) !important;color:var(--dwc-text);font:inherit;font-size:16px;line-height:20px;height:38px;padding:9px 14px !important;margin:0;border-radius:19px;-webkit-appearance:none;appearance:none;}',
        '.dwc-sq::placeholder{color:var(--dwc-hint);}',
        '.dwc-sr{display:none;}',
        '.dwc-ep.srch .dwc-eg:not(.dwc-sr){display:none;}',
        '.dwc-ep.srch .dwc-sr{display:grid;}',
        '.dwc-rec{flex:1;min-width:0;display:none;align-items:center;gap:8px;padding:0 6px;color:var(--dwc-text);}',
        '.dwc.rec .dwc-rec{display:flex;}',
        '.dwc.rec .dwc-edit{display:none;}',
        '.dwc-dot{width:11px;height:11px;border-radius:50%;background:#ef4444;animation:dwcblink 1s infinite;flex:0 0 auto;}',
        '@keyframes dwcblink{50%{opacity:.25}}',
        '.dwc-time{font-variant-numeric:tabular-nums;font-size:16px;min-width:42px;}',
        '.dwc-hintrec{flex:1;min-width:0;color:var(--dwc-hint);font-size:13.5px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;}',
        '.dwc-slide{flex:1;min-width:0;text-align:center;color:var(--dwc-hint);font-size:14.5px;white-space:nowrap;overflow:hidden;text-overflow:clip;will-change:transform;}',
        '.dwc-slide i{font-style:normal;font-size:19px;margin-right:5px;display:inline-block;animation:dwcnudge 1.1s infinite;}',
        '@keyframes dwcnudge{50%{transform:translateX(-5px)}}',
        '.dwc.willcancel .dwc-slide{color:#ef4444;}',
        '.dwc-fab{touch-action:none;user-select:none;-webkit-user-select:none;-webkit-touch-callout:none;transition:transform .15s;position:relative;z-index:2;}',
        '.dwc.hold .dwc-fab{transform:scale(1.45);}',
        '.dwc-lock{position:absolute;right:2px;bottom:62px;width:42px;padding:11px 0 9px;border-radius:22px;background:var(--dwc-pill);color:var(--dwc-text);display:none;flex-direction:column;align-items:center;gap:7px;box-shadow:0 2px 10px rgba(0,0,0,.3);transition:transform .1s;z-index:1;}',
        '.dwc.hold .dwc-lock{display:flex;}',
        '.dwc-lock svg{width:20px;height:20px;display:block;}',
        '.dwc-lock svg:last-of-type{width:16px;height:16px;opacity:.7;animation:dwcup 1.1s infinite;}',
        '@keyframes dwcup{50%{transform:translateY(-4px)}}',
        '.dwc-lktip{position:absolute;right:50px;top:50%;transform:translateY(-50%);white-space:nowrap;font-size:12.5px;background:var(--dwc-pill);color:var(--dwc-hint);padding:6px 10px;border-radius:12px;box-shadow:0 2px 10px rgba(0,0,0,.25);}',
        '.dwc-dock{display:none;background:var(--dwc-pill);border-radius:24px;padding:10px 12px 8px;color:var(--dwc-text);}',
        '.dwc.lock .dwc-dock{display:block;}',
        '.dwc.lock .dwc-row{display:none;}',
        '.dwc-dtop{display:flex;align-items:center;gap:10px;height:40px;}',
        '.dwc-wave{flex:1;min-width:0;height:34px;display:block;}',
        '.dwc-prev{display:none;color:var(--dwc-text);}',
        '.dwc.paused .dwc-prev{display:flex;}',
        '.dwc.paused .dwc-dot{animation:none;opacity:.55;}',
        '.dwc-dbot{display:flex;align-items:center;justify-content:space-between;margin-top:6px;}',
        '.dwc-dbot .dwc-ic{color:var(--dwc-hint);}',
        '.dwc-pz{flex:0 0 auto;width:52px;height:52px;margin:0;padding:0;border:0;border-radius:50%;background:#ef4444;color:#fff;display:flex;align-items:center;justify-content:center;cursor:pointer;box-shadow:0 2px 6px rgba(0,0,0,.3);}',
        '.dwc-pz svg{width:26px;height:26px;display:block;}',
        '.dwv{display:flex;align-items:center;gap:10px;margin-top:8px;min-width:250px;max-width:100%;}',
        '.dwv-btn{flex:0 0 auto;width:38px;height:38px;border:0;border-radius:50%;padding:0;background:#00A884;color:#fff;display:flex;align-items:center;justify-content:center;cursor:pointer;}',
        '.dwv-btn svg{width:22px;height:22px;display:block;}',
        '.dwv-mid{flex:1;min-width:0;}',
        '.dwv-wave{position:relative;height:32px;display:flex;align-items:center;gap:2px;cursor:pointer;touch-action:pan-y;user-select:none;-webkit-user-select:none;outline:0;}',
        '.dwv-b{flex:1 1 0;min-width:2px;max-height:100%;border-radius:2px;background:rgba(127,127,127,.42);}',
        '.dwv-b.on{background:#00A884;}',
        '.dwv-knob{position:absolute;top:50%;width:13px;height:13px;margin:-6.5px 0 0 -6.5px;border-radius:50%;background:#00A884;left:0;box-shadow:0 1px 3px rgba(0,0,0,.35);pointer-events:none;}',
        '.dwv-time{display:block;margin-top:4px;font-size:11.5px;opacity:.75;font-variant-numeric:tabular-nums;}',
        '.dwv-speed{flex:0 0 auto;min-width:40px;height:26px;border:0;border-radius:13px;background:rgba(127,127,127,.28);color:inherit;font:inherit;font-size:12px;font-weight:800;cursor:pointer;}'
    ].join('\n');
    if (!document.getElementById('dwc-css')) {
        var st = document.createElement('style'); st.id = 'dwc-css'; st.textContent = css; document.head.appendChild(st);
    }

    function mk(tag, cls, html) { var e = document.createElement(tag); if (cls) e.className = cls; if (html) e.innerHTML = html; return e; }
    function mmss(ms) { var s = Math.max(0, Math.round(ms / 1000)); return Math.floor(s / 60) + ':' + ('0' + (s % 60)).slice(-2); }
    function toDataUrl(blob) {
        return new Promise(function (resolve, reject) {
            var r = new FileReader(); r.onload = function () { resolve(String(r.result)); }; r.onerror = function () { reject(new Error('Could not read the recording.')); }; r.readAsDataURL(blob);
        });
    }
    // A recording comes from the server as a base64 text link. Playing a multi-hundred-kilobyte text link directly is unreliable on some phones,
    // so it is turned into a real audio file in memory first.
    function dwBlobUrl(url) {
        try {
            var m = /^data:([^;,]+)[^,]*;base64,(.*)$/.exec(url);
            if (!m) return url;
            var bin = atob(m[2]), n = bin.length, bytes = new Uint8Array(n);
            for (var i = 0; i < n; i++) bytes[i] = bin.charCodeAt(i);
            return URL.createObjectURL(new Blob([bytes], { type: m[1] }));
        } catch (e) { return url; }
    }
    function pickType() {
        if (!window.MediaRecorder || !MediaRecorder.isTypeSupported) return '';
        var list = ['audio/webm;codecs=opus', 'audio/ogg;codecs=opus', 'audio/webm', 'audio/mp4'];
        for (var i = 0; i < list.length; i++) if (MediaRecorder.isTypeSupported(list[i])) return list[i];
        return '';
    }

    /* ---------------------------------------------------------------- sounds, haptics and waveform helpers */
    var sharedCtx = null;
    function getCtx() {
        var AC = window.AudioContext || window.webkitAudioContext;
        if (!sharedCtx && AC) { try { sharedCtx = new AC(); } catch (e) { sharedCtx = null; } }
        if (sharedCtx && sharedCtx.state === 'suspended') { try { sharedCtx.resume(); } catch (e) { /* ignore */ } }
        return sharedCtx;
    }
    function tone(c, t, f0, f1, dur, vol, type) {
        var o = c.createOscillator(), g = c.createGain();
        o.type = type || 'sine'; o.frequency.setValueAtTime(f0, t);
        if (f1) o.frequency.exponentialRampToValueAtTime(f1, t + dur);
        g.gain.setValueAtTime(0.0001, t); g.gain.exponentialRampToValueAtTime(vol, t + 0.012); g.gain.exponentialRampToValueAtTime(0.0001, t + dur);
        o.connect(g); g.connect(c.destination); o.start(t); o.stop(t + dur + 0.03);
    }
    function swoosh(c, t, dur, vol) {
        var n = Math.max(1, Math.floor(c.sampleRate * dur)), buf = c.createBuffer(1, n, c.sampleRate), d = buf.getChannelData(0);
        for (var i = 0; i < n; i++) d[i] = (Math.random() * 2 - 1) * (1 - i / n);
        var s = c.createBufferSource(), f = c.createBiquadFilter(), g = c.createGain();
        s.buffer = buf; f.type = 'bandpass'; f.frequency.setValueAtTime(1400, t); f.frequency.exponentialRampToValueAtTime(5200, t + dur);
        g.gain.setValueAtTime(vol, t); g.gain.exponentialRampToValueAtTime(0.0001, t + dur);
        s.connect(f); f.connect(g); g.connect(c.destination); s.start(t); s.stop(t + dur + 0.02);
    }
    var SOUND = {
        start: function (c, t) { tone(c, t, 660, null, 0.06, 0.2); tone(c, t + 0.06, 880, null, 0.07, 0.2); },
        cancel: function (c, t) { tone(c, t, 440, 290, 0.24, 0.16); },
        send: function (c, t) { tone(c, t, 880, 1320, 0.07, 0.2, 'triangle'); swoosh(c, t + 0.01, 0.13, 0.22); }
    };
    function chime(name) { try { var c = getCtx(); if (c) SOUND[name](c, c.currentTime + 0.01); } catch (e) { /* sound is a bonus, never a problem */ } }
    function buzz(ms) { try { if (navigator.vibrate) navigator.vibrate(ms); } catch (e) { /* ignore */ } }

    // The loudness of the recording as a few bars (0-99 each), tallest bar scaled to 99 so quiet recordings still look good.
    function peaks(samples, n) {
        var out = [], mx = 0, i, j;
        if (!samples.length) return out;
        for (i = 0; i < n; i++) {
            var a = Math.floor(i * samples.length / n), b = Math.max(a + 1, Math.floor((i + 1) * samples.length / n)), m = 0;
            for (j = a; j < b && j < samples.length; j++) if (samples[j] > m) m = samples[j];
            out.push(m); if (m > mx) mx = m;
        }
        return out.map(function (m) { return Math.max(8, Math.round((mx > 0 ? m / mx : 0) * 99)); });
    }
    // Bars for a voice note that was saved without any (older messages): a steady-looking speech shape that is the same every time for the same message.
    function fakePeaks(seedText, n) {
        var h = 2166136261, i;
        for (i = 0; i < seedText.length; i++) { h ^= seedText.charCodeAt(i); h = Math.imul(h, 16777619); }
        var s = h >>> 0, out = [];
        function rnd() { s = (s + 0x6D2B79F5) >>> 0; var t = s; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; }
        var prev = 0.5;
        for (i = 0; i < n; i++) { prev = prev * 0.45 + rnd() * 0.55; out.push(Math.round((0.16 + 0.84 * Math.pow(prev, 0.9) * (0.7 + 0.3 * Math.sin(i / n * Math.PI))) * 99)); }
        return out;
    }
    function readPeaks(file, n) {
        var w = file && file.waveform, arr = [];
        if (typeof w === 'string') arr = w.split(',').map(Number); else if (Array.isArray(w)) arr = w.map(Number);
        arr = arr.filter(function (x) { return isFinite(x); });
        if (arr.length < 4) return fakePeaks(String((file && (file.id || file.name)) || 'voice'), n);
        var out = [];
        for (var i = 0; i < n; i++) {
            var a = Math.floor(i * arr.length / n), b = Math.max(a + 1, Math.floor((i + 1) * arr.length / n)), m = 0;
            for (var j = a; j < b && j < arr.length; j++) if (arr[j] > m) m = arr[j];
            out.push(Math.max(8, Math.min(99, m)));
        }
        return out;
    }

    /* ---------------------------------------------------------------- the box */
    function composer(host, opts) {
        opts = opts || {};
        var shrink = opts.shrink, pics = [], busy = false, rec = null, tick = null, emoOpen = false, egBuilt = false, sampler = null, raf = 0, pvAudio = null, pvUrl = null, g = null;
        var root = mk('div', 'dwc ' + (opts.theme === 'light' ? 'dwc-light' : 'dwc-dark'));
        var picsBox = mk('div', 'dwc-pics');
        var row = mk('div', 'dwc-row');
        var pill = mk('div', 'dwc-pill');
        var emojiBtn = mk('button', 'dwc-ic dwc-edit', ICON.smile); emojiBtn.type = 'button'; emojiBtn.setAttribute('aria-label', 'Emoji');
        var ta = mk('textarea', 'dwc-text dwc-edit'); ta.rows = 1; ta.maxLength = 2000; ta.placeholder = opts.placeholder || 'Message';
        var clipBtn = mk('button', 'dwc-ic dwc-edit', ICON.clip); clipBtn.type = 'button'; clipBtn.setAttribute('aria-label', 'Attach a photo');
        var camBtn = mk('button', 'dwc-ic dwc-edit', ICON.cam); camBtn.type = 'button'; camBtn.setAttribute('aria-label', 'Take a photo');
        var recBox = mk('div', 'dwc-rec');
        recBox.appendChild(mk('span', 'dwc-dot'));
        var timeEl = mk('span', 'dwc-time', '0:00'); recBox.appendChild(timeEl);
        var slideEl = mk('span', 'dwc-slide', '<i>&#8249;</i>Slide to cancel'); recBox.appendChild(slideEl);
        var fab = mk('button', 'dwc-fab', ICON.mic); fab.type = 'button'; fab.setAttribute('aria-label', 'Record a voice note');
        var lockEl = mk('div', 'dwc-lock', '<span class="dwc-lktip">Slide up to lock</span>' + ICON.lock + ICON.chev);
        var dock = mk('div', 'dwc-dock'), dTop = mk('div', 'dwc-dtop'), dBot = mk('div', 'dwc-dbot');
        var prevBtn = mk('button', 'dwc-ic dwc-prev', ICON.play); prevBtn.type = 'button'; prevBtn.setAttribute('aria-label', 'Listen to what you recorded');
        var dTime = mk('span', 'dwc-time', '0:00'), wave = mk('canvas', 'dwc-wave');
        var trash = mk('button', 'dwc-ic', ICON.trash); trash.type = 'button'; trash.setAttribute('aria-label', 'Discard the recording');
        var pauseBtn = mk('button', 'dwc-pz', ICON.pause); pauseBtn.type = 'button'; pauseBtn.setAttribute('aria-label', 'Pause the recording');
        var dSend = mk('button', 'dwc-fab', ICON.send); dSend.type = 'button'; dSend.setAttribute('aria-label', 'Send the voice note');
        dTop.appendChild(prevBtn); dTop.appendChild(mk('span', 'dwc-dot')); dTop.appendChild(dTime); dTop.appendChild(wave);
        dBot.appendChild(trash); dBot.appendChild(pauseBtn); dBot.appendChild(dSend);
        dock.appendChild(dTop); dock.appendChild(dBot);

        var ep = mk('div', 'dwc-ep'), eg = mk('div', 'dwc-eg'), et = mk('div', 'dwc-et'), heads = [];
        ep.appendChild(eg); ep.appendChild(et);

        pill.appendChild(emojiBtn); pill.appendChild(ta); pill.appendChild(clipBtn); pill.appendChild(camBtn); pill.appendChild(recBox);
        row.appendChild(pill); row.appendChild(fab);
        root.appendChild(picsBox); root.appendChild(row); root.appendChild(dock); root.appendChild(ep); root.appendChild(lockEl); host.appendChild(root);

        function err(m) { if (opts.onError) opts.onError(m || ''); }
        function grow() { ta.style.height = '38px'; ta.style.height = Math.min(110, Math.max(38, ta.scrollHeight)) + 'px'; }
        function hasContent() { return !!ta.value.trim() || pics.length > 0; }
        function refresh() {
            var send = hasContent();
            fab.innerHTML = send ? ICON.send : ICON.mic;
            fab.setAttribute('aria-label', send ? 'Send' : 'Record a voice note');
            fab.disabled = busy; clipBtn.disabled = busy || pics.length >= MAX_PHOTOS; camBtn.disabled = busy || pics.length >= MAX_PHOTOS; ta.disabled = busy;
            picsBox.textContent = '';
            pics.forEach(function (p, i) {
                var t = mk('div', 'dwc-thumb'); var im = mk('img'); im.src = p.data; im.alt = '';
                var x = mk('button'); x.type = 'button'; x.setAttribute('aria-label', 'Remove photo'); x.textContent = '\u00D7';
                x.addEventListener('click', function () { pics.splice(i, 1); refresh(); });
                t.appendChild(im); t.appendChild(x); picsBox.appendChild(t);
            });
        }

        function pickPhoto(capture) {
            if (busy || pics.length >= MAX_PHOTOS) return;
            var input = document.createElement('input'); input.type = 'file'; input.accept = 'image/*'; if (capture) input.setAttribute('capture', 'environment'); input.style.display = 'none';
            input.addEventListener('change', function () {
                var f = input.files && input.files[0]; input.remove(); if (!f) return;
                Promise.resolve(shrink ? shrink(f) : toDataUrl(f)).then(function (data) {
                    pics.push({ name: (f.name || 'photo').replace(/\.[^.]*$/, '') + '.jpg', data: data }); err(''); refresh();
                }).catch(function (e) { err((e && e.message) || 'Could not add that photo.'); });
            });
            document.body.appendChild(input); input.click();
        }
        function send(payload) {
            busy = true; refresh(); err(''); chime('send');
            return Promise.resolve(opts.onSend(payload)).then(function () { return true; }, function (e) { err((e && e.message) || 'Could not send. Please try again.'); return false; })
                .then(function (ok) { busy = false; refresh(); return ok; });
        }
        function sendTyped() {
            var text = ta.value.trim();
            if (!text && !pics.length) return;
            send({ message: text, files: pics.map(function (p) { return { name: p.name, data: p.data }; }) }).then(function (ok) {
                if (ok) { ta.value = ''; pics = []; grow(); refresh(); }
            });
        }
        function elapsed(r) { return r.acc + (r.paused ? 0 : Date.now() - r.seg); }
        function stopTimer() {
            if (tick) { clearInterval(tick); tick = null; }
            if (sampler) { clearInterval(sampler); sampler = null; }
            if (raf) { cancelAnimationFrame(raf); raf = 0; }
        }
        function stopPreview() {
            if (pvAudio) { try { pvAudio.pause(); } catch (e) { /* ignore */ } pvAudio = null; }
            if (pvUrl) { URL.revokeObjectURL(pvUrl); pvUrl = null; }
            prevBtn.innerHTML = ICON.play; prevBtn.setAttribute('aria-label', 'Listen to what you recorded');
        }
        function showUi(state) {      // state: '' (idle), 'hold' (finger down) or 'lock' (hands-free)
            root.classList.toggle('rec', !!state); root.classList.toggle('hold', state === 'hold'); root.classList.toggle('lock', state === 'lock');
            if (!state) {
                root.classList.remove('paused', 'willcancel');
                slideEl.style.transform = ''; slideEl.style.opacity = ''; lockEl.style.transform = '';
                pauseBtn.innerHTML = ICON.pause; pauseBtn.setAttribute('aria-label', 'Pause the recording');
            }
        }
        function endRecording(keep) {
            var r = rec; stopTimer(); stopPreview();
            if (!r) { showUi(''); return Promise.resolve(null); }
            var ms = Math.min(MAX_MS, elapsed(r));
            rec = null; showUi(''); refresh();
            return new Promise(function (resolve) {
                r.mr.onstop = function () {
                    r.stream.getTracks().forEach(function (t) { t.stop(); });
                    try { if (r.src) r.src.disconnect(); } catch (e) { /* ignore */ }
                    if (!keep) { resolve(null); return; }
                    var blob = new Blob(r.chunks, { type: r.mr.mimeType || r.type || 'audio/webm' });
                    resolve({ blob: blob, ms: ms, waveform: peaks(r.samples, 48).join(',') });
                };
                try { if (r.mr.state !== 'inactive') r.mr.stop(); else r.mr.onstop(); } catch (e) { r.mr.onstop(); }
            });
        }
        function cancelRec() { chime('cancel'); endRecording(false); }

        // ---- the microphone: opened about 150 ms after the start chime so the chime is not recorded
        function openMic() {
            return navigator.mediaDevices.getUserMedia({ audio: { channelCount: 1, sampleRate: { ideal: 48000 }, echoCancellation: true, noiseSuppression: true, autoGainControl: true } }).catch(function () {
                return navigator.mediaDevices.getUserMedia({ audio: true });
            }).then(function (stream) {
                var type = pickType(), mr;
                try { mr = type ? new MediaRecorder(stream, { mimeType: type, audioBitsPerSecond: 32000 }) : new MediaRecorder(stream); }
                catch (e) { stream.getTracks().forEach(function (t) { t.stop(); }); throw new Error('Voice notes are not available on this phone.'); }
                var r = { mr: mr, stream: stream, chunks: [], type: type, acc: 0, seg: Date.now(), paused: false, locked: false, samples: [], live: [] };
                var c = getCtx();
                if (c) {
                    try { r.src = c.createMediaStreamSource(stream); r.an = c.createAnalyser(); r.an.fftSize = 512; r.src.connect(r.an); r.buf = new Uint8Array(r.an.fftSize); } catch (e) { r.an = null; }
                }
                mr.ondataavailable = function (e) { if (e.data && e.data.size) r.chunks.push(e.data); };
                mr.start(1000);
                return r;
            });
        }
        function sample(r) {
            var lv;
            if (r.an) {
                r.an.getByteTimeDomainData(r.buf);
                var s = 0, i;
                for (i = 0; i < r.buf.length; i++) { var v = (r.buf[i] - 128) / 128; s += v * v; }
                lv = Math.min(1, Math.sqrt(s / r.buf.length) * 4);
            } else lv = 0.15 + Math.random() * 0.3;
            r.samples.push(lv); r.live.push(lv); if (r.live.length > 400) r.live.shift();
        }
        function updateTime() {
            if (!rec) return;
            var ms = elapsed(rec), t = mmss(ms); timeEl.textContent = t; dTime.textContent = t;
            if (ms >= MAX_MS) finishRecording();
        }
        function startSampler(r) {
            if (sampler) clearInterval(sampler);
            sampler = setInterval(function () { if (rec === r && !r.paused) sample(r); }, 60);
        }
        function draw() {
            raf = 0;
            if (!rec || !rec.locked) return;
            var c = wave, dpr = window.devicePixelRatio || 1, w = c.clientWidth, h = c.clientHeight;
            if (w && (c.width !== Math.round(w * dpr) || c.height !== Math.round(h * dpr))) { c.width = Math.round(w * dpr); c.height = Math.round(h * dpr); }
            var x = c.getContext('2d'); x.setTransform(dpr, 0, 0, dpr, 0, 0); x.clearRect(0, 0, w, h);
            var bw = 3, gap = 2, n = Math.floor(w / (bw + gap)), live = rec.live, i;
            x.fillStyle = rec.paused ? 'rgba(134,150,160,.9)' : (getComputedStyle(root).getPropertyValue('--dwc-text') || '#e9edef');
            for (i = 0; i < n; i++) {
                var idx = live.length - 1 - i; if (idx < 0) { x.globalAlpha = .35; x.fillRect(w - (i + 1) * (bw + gap), h / 2 - 1, bw, 2); continue; }
                x.globalAlpha = 1;
                var bh = Math.max(3, Math.min(h, live[idx] * h * 1.15)), bx = w - (i + 1) * (bw + gap);
                x.fillRect(bx, (h - bh) / 2, bw, bh);
            }
            x.globalAlpha = 1;
            if (!rec.paused) raf = requestAnimationFrame(draw);
        }
        function lockRec() {
            if (!rec || rec.locked) return;
            rec.locked = true; showUi('lock'); buzz(50); refresh();
            if (!raf) raf = requestAnimationFrame(draw);
        }
        function pauseRec() {
            var r = rec; if (!r || r.paused || r.mr.state !== 'recording') return;
            try { r.mr.pause(); } catch (e) { err('Could not pause the recording.'); return; }
            r.acc += Date.now() - r.seg; r.paused = true;
            try { r.mr.requestData(); } catch (e) { /* the parts so far are already saved every second */ }
            root.classList.add('paused'); pauseBtn.innerHTML = ICON.mic; pauseBtn.setAttribute('aria-label', 'Resume the recording');
            updateTime(); if (raf) { cancelAnimationFrame(raf); raf = 0; } draw();
        }
        function resumeRec() {
            var r = rec; if (!r || !r.paused) return;
            stopPreview();
            try { r.mr.resume(); } catch (e) { err('Could not resume the recording.'); return; }
            r.seg = Date.now(); r.paused = false;
            root.classList.remove('paused'); pauseBtn.innerHTML = ICON.pause; pauseBtn.setAttribute('aria-label', 'Pause the recording');
            if (!raf) raf = requestAnimationFrame(draw);
        }
        function togglePreview() {
            if (!rec || !rec.paused) return;
            if (pvAudio && !pvAudio.paused) { pvAudio.pause(); return; }
            stopPreview();
            pvUrl = URL.createObjectURL(new Blob(rec.chunks, { type: rec.mr.mimeType || rec.type || 'audio/webm' }));
            pvAudio = new Audio(pvUrl);
            pvAudio.addEventListener('play', function () { prevBtn.innerHTML = ICON.pause; });
            pvAudio.addEventListener('pause', function () { prevBtn.innerHTML = ICON.play; });
            pvAudio.addEventListener('ended', function () { prevBtn.innerHTML = ICON.play; });
            pvAudio.play().catch(function () { err('Could not play the recording so far.'); });
        }
        function micFail(e) {
            err(e && (e.name === 'NotAllowedError' || e.name === 'SecurityError') ? 'Please allow the microphone for DeenWallet Transfer in your phone settings, then try again.'
                : ((e && e.message && /not available/.test(e.message)) ? e.message : 'Could not start the microphone.'));
        }
        function activate(r) {
            rec = r; closeEmoji(false); timeEl.textContent = '0:00'; dTime.textContent = '0:00';
            startSampler(r); tick = setInterval(updateTime, 250); refresh();
        }
        function startMic(gs) {
            openMic().then(function (r) {
                if (g !== gs || gs.dead) {            // the finger was lifted by the system before the microphone was ready
                    r.stream.getTracks().forEach(function (t) { t.stop(); }); try { if (r.mr.state !== 'inactive') r.mr.stop(); } catch (e) { /* ignore */ }
                    return;
                }
                gs.started = true; activate(r);
                if (gs.lockReq) lockRec();
                if (gs.kb) { g = null; return; }
                if (gs.up) release(gs);
            }).catch(function (e) { abortGesture(); micFail(e); });
        }
        function abortGesture() {
            if (g) g.dead = true; g = null;
            if (!rec) showUi(''); else endRecording(false);
        }
        // finger lifted: a long hold sends, a slide to the left cancels, a quick tap keeps recording hands-free
        function release(gs) {
            var r = rec; g = null;
            if (!r || r.locked) return;
            if (gs.dx < -HOLD_CANCEL) { cancelRec(); return; }
            if (gs.upT - gs.t0 < 450) { lockRec(); return; }
            finishRecording();
        }
        function finishRecording() {
            endRecording(true).then(function (res) {
                if (!res) return;
                if (res.ms < 700 || res.blob.size < 400) { err('That recording was too short.'); return; }
                return toDataUrl(res.blob).then(function (data) {
                    var ext = /ogg/.test(res.blob.type) ? '.ogg' : /mp4|aac/.test(res.blob.type) ? '.m4a' : '.webm';
                    return send({ message: '', files: [{ name: 'voice-note' + ext, data: data, durationMs: res.ms, waveform: res.waveform }] });
                });
            }).catch(function (e) { err((e && e.message) || 'Could not send the voice note.'); });
        }

        // WhatsApp-style emoji panel: it takes the place of the phone keyboard; the button then turns into a keyboard.
        function setCaret(p) { try { ta.selectionStart = ta.selectionEnd = p; } catch (e) { /* ignore */ } }
        function putEmoji(e) {
            var s = ta.selectionStart == null ? ta.value.length : ta.selectionStart, t = ta.selectionEnd == null ? s : ta.selectionEnd;
            if (ta.value.length - (t - s) + e.length > 2000) return;
            ta.value = ta.value.slice(0, s) + e + ta.value.slice(t); setCaret(s + e.length); grow(); refresh();
            saveRecent(e);
        }
        function backspace() {
            var s = ta.selectionStart == null ? ta.value.length : ta.selectionStart, e = ta.selectionEnd == null ? s : ta.selectionEnd, n = s;
            if (s !== e) ta.value = ta.value.slice(0, s) + ta.value.slice(e);
            else if (s > 0) {
                var before = ta.value.slice(0, s);
                var segs = window.Intl && Intl.Segmenter ? Array.from(new Intl.Segmenter(undefined, { granularity: 'grapheme' }).segment(before)).map(function (x) { return x.segment; }) : Array.from(before);
                n = s - (segs.pop() || '').length; ta.value = ta.value.slice(0, n) + ta.value.slice(s);
            }
            setCaret(n); grow(); refresh();
        }
        // The sections: Recently used, then the eight lists grouped as the phone keyboards do.
        var SECTIONS = [
            ['Smileys & People', EMO[0][1].concat(EMO[1][1]), '\uD83D\uDE00'],
            ['Animals & Nature', EMO[2][1], '\uD83D\uDC36'],
            ['Food & Drink', EMO[3][1], '\uD83C\uDF54'],
            ['Activities', EMO[4][1], '\u26BD'],
            ['Travel & Places', EMO[5][1], '\uD83D\uDE97'],
            ['Objects', EMO[6][1], '\uD83D\uDCA1'],
            ['Symbols', EMO[7][1], '\u2764\uFE0F']
        ];
        var recBox = mk('div', 'dwc-er'), sq = mk('input', 'dwc-sq'), sr = mk('div', 'dwc-eg dwc-sr'), tabs = [];
        sq.type = 'search'; sq.placeholder = 'Search emoji'; sq.setAttribute('aria-label', 'Search emoji'); sq.autocomplete = 'off'; sq.maxLength = 30;
        var sqBox = mk('div', 'dwc-es'); sqBox.appendChild(sq); ep.insertBefore(sqBox, eg); ep.insertBefore(sr, et);
        function emojiBtnEl(e) {
            var b = mk('button'); b.type = 'button'; b.textContent = e;
            b.addEventListener('click', function () { putEmoji(e); });
            return b;
        }
        function renderRecent() {
            recBox.textContent = '';
            var list = readRecent();
            if (!list.length) { var n = mk('div', 'dwc-en'); n.textContent = 'Emojis you use will show here.'; recBox.appendChild(n); return; }
            list.forEach(function (e) { recBox.appendChild(emojiBtnEl(e)); });
        }
        function goTo(i) { eg.scrollTop = Math.max(0, heads[i].offsetTop - 4); }
        function search(q) {
            q = q.toLowerCase().trim();
            ep.classList.toggle('srch', !!q);
            if (!q) return;
            var words = q.split(/\s+/), found = [];
            SECTIONS.forEach(function (sec) {
                sec[1].forEach(function (e) {
                    var text = ((EMO_KW[e.replace(/\uFE0F/g, '')] || '') + ' ' + sec[0]).toLowerCase();
                    for (var k = 0; k < words.length; k++) if (text.indexOf(words[k]) < 0) return;
                    if (found.indexOf(e) < 0 && found.length < 120) found.push(e);
                });
            });
            sr.textContent = '';
            if (!found.length) { var n = mk('div', 'dwc-en'); n.textContent = 'No emoji found.'; sr.appendChild(n); return; }
            found.forEach(function (e) { sr.appendChild(emojiBtnEl(e)); });
        }
        function buildEmoji() {
            if (egBuilt) return; egBuilt = true;
            var h0 = mk('div', 'dwc-eh'); h0.textContent = 'Recently used'; eg.appendChild(h0); heads.push(h0); eg.appendChild(recBox);
            var t0 = mk('button', '', '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="8.6" fill="none" stroke="currentColor" stroke-width="2"/><path d="M12 7v5.2l3.3 2" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/></svg>');
            t0.type = 'button'; t0.setAttribute('aria-label', 'Recently used'); t0.addEventListener('click', function () { sq.value = ''; search(''); renderRecent(); goTo(0); });
            et.appendChild(t0); tabs.push(t0);
            SECTIONS.forEach(function (sec, i) {
                var h = mk('div', 'dwc-eh'); h.textContent = sec[0]; eg.appendChild(h); heads.push(h);
                sec[1].forEach(function (e) { eg.appendChild(emojiBtnEl(e)); });
                var tb = mk('button'); tb.type = 'button'; tb.textContent = sec[2]; tb.setAttribute('aria-label', sec[0]);
                tb.addEventListener('click', function () { sq.value = ''; search(''); goTo(i + 1); });
                et.appendChild(tb); tabs.push(tb);
            });
            var bs = mk('button', 'dwc-bs'); bs.type = 'button'; bs.textContent = '\u232B'; bs.setAttribute('aria-label', 'Delete');
            bs.addEventListener('click', backspace); et.appendChild(bs);
            eg.addEventListener('scroll', function () {
                var k = 0; for (var i = 0; i < heads.length; i++) if (heads[i].offsetTop - 8 <= eg.scrollTop) k = i;
                for (var j = 0; j < tabs.length; j++) tabs[j].classList.toggle('on', j === k);
            });
            sq.addEventListener('input', function () { search(sq.value); });
            // Typing in the search box brings the phone keyboard up, so the panel gets shorter then; it is never keyboard plus a full panel.
            sq.addEventListener('focus', function () { ep.style.height = Math.min(panelH, 190) + 'px'; });
            sq.addEventListener('blur', function () { ep.style.height = panelH + 'px'; });
            // Tapping an emoji must not take the cursor away from the message box (and must not raise the keyboard).
            ep.addEventListener('mousedown', function (ev) { if (ev.target !== sq) ev.preventDefault(); });
            tabs[0].classList.add('on');
        }
        var panelH = 300;
        function openEmoji() {
            if (emoOpen || busy) return;
            buildEmoji();
            var base = Math.max(280, Math.min(lastKb || 300, 320));
            panelH = Math.max(220, Math.min(base, Math.round((window.innerHeight || 700) * 0.5)));
            ep.style.height = panelH + 'px';
            sq.value = ''; search(''); renderRecent();
            root.classList.remove('emo-hold');
            emoOpen = true; root.classList.add('emo');
            eg.scrollTop = readRecent().length ? 0 : Math.max(0, heads[1].offsetTop - 4);
            emojiBtn.innerHTML = ICON.kbd; emojiBtn.setAttribute('aria-label', 'Keyboard');
            ta.blur(); ta.setAttribute('inputmode', 'none'); ta.focus();      // caret stays, phone keyboard stays hidden
        }
        var holdTimer = 0;
        function closeEmoji(showKeyboard) {
            if (!emoOpen) return false;
            emoOpen = false; root.classList.remove('emo');
            emojiBtn.innerHTML = ICON.smile; emojiBtn.setAttribute('aria-label', 'Emoji');
            ta.blur(); ta.removeAttribute('inputmode');
            if (showKeyboard) {
                // The panel stays until the phone keyboard has come up, so the page does not jump.
                root.classList.add('emo-hold'); clearTimeout(holdTimer);
                holdTimer = setTimeout(function () { root.classList.remove('emo-hold'); }, 380);
                ta.focus();
            }
            return true;
        }
        emoComposers.push(closeEmoji);
        emojiBtn.addEventListener('click', function () { if (emoOpen) closeEmoji(true); else openEmoji(); });
        ta.addEventListener('click', function () { if (emoOpen) closeEmoji(true); });
        clipBtn.addEventListener('click', function () { closeEmoji(false); pickPhoto(false); });
        camBtn.addEventListener('click', function () { closeEmoji(false); pickPhoto(true); });
        ta.addEventListener('input', function () { grow(); refresh(); });

        // ---- hold the green button: slide left to cancel, slide up to lock; a quick tap records hands-free
        fab.addEventListener('pointerdown', function (e) {
            if (e.button > 0 || busy || rec || g || hasContent()) return;
            if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia || !window.MediaRecorder) { err('Voice notes are not available on this phone.'); return; }
            e.preventDefault(); err('');
            try { fab.setPointerCapture(e.pointerId); } catch (x) { /* ignore */ }
            closeEmoji(false);
            var gs = g = { id: e.pointerId, x0: e.clientX, y0: e.clientY, t0: Date.now(), dx: 0, up: false, upT: 0, started: false, dead: false, lockReq: false };
            getCtx(); chime('start'); buzz(50);
            showUi('hold'); timeEl.textContent = '0:00';
            setTimeout(function () { if (g === gs && !gs.dead) startMic(gs); }, 150);
        });
        fab.addEventListener('pointermove', function (e) {
            if (!g || e.pointerId !== g.id) return;
            var dx = e.clientX - g.x0, dy = e.clientY - g.y0; g.dx = dx;
            slideEl.style.transform = dx < 0 ? 'translateX(' + Math.max(dx * 0.5, -110) + 'px)' : '';
            slideEl.style.opacity = String(Math.max(0.25, 1 + Math.min(0, dx) / 220));
            root.classList.toggle('willcancel', dx < -HOLD_CANCEL);
            lockEl.style.transform = dy < 0 ? 'translateY(' + Math.max(dy * 0.5, -46) + 'px)' : '';
            if (dy < -HOLD_LOCK) { if (rec) lockRec(); else g.lockReq = true; }
        });
        function liftOrCancel(e, cancelled) {
            if (!g || e.pointerId !== g.id) return;
            var gs = g; gs.up = true; gs.upT = Date.now(); gs.dx = e.clientX - gs.x0;
            try { fab.releasePointerCapture(e.pointerId); } catch (x) { /* ignore */ }
            if (!gs.started) { if (cancelled) abortGesture(); return; }      // not started yet: the microphone answer decides (a quick tap keeps it hands-free)
            if (cancelled) { g = null; lockRec(); return; }                  // the system took the touch away: keep the recording, hands-free
            release(gs);
        }
        fab.addEventListener('pointerup', function (e) { liftOrCancel(e, false); });
        fab.addEventListener('pointercancel', function (e) { liftOrCancel(e, true); });
        fab.addEventListener('contextmenu', function (e) { e.preventDefault(); });
        // keyboard / screen reader: Enter or Space starts a hands-free recording; the green button also sends typed text and photos
        fab.addEventListener('click', function (e) {
            if (hasContent()) { sendTyped(); return; }
            if (e.detail === 0 && !rec && !g && !busy) {
                if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia || !window.MediaRecorder) { err('Voice notes are not available on this phone.'); return; }
                var gs = g = { id: -1, x0: 0, y0: 0, t0: Date.now(), dx: 0, up: false, upT: 0, started: false, dead: false, lockReq: true, kb: true };
                getCtx(); chime('start'); buzz(50); showUi('hold');
                setTimeout(function () { if (g === gs && !gs.dead) { gs.up = false; startMic(gs); } }, 150);
            }
        });
        trash.addEventListener('click', cancelRec);
        pauseBtn.addEventListener('click', function () { if (rec && rec.paused) resumeRec(); else pauseRec(); });
        dSend.addEventListener('click', finishRecording);
        prevBtn.addEventListener('click', togglePreview);
        refresh();
        return {
            clear: function () { endRecording(false); ta.value = ''; pics = []; grow(); closeEmoji(false); refresh(); err(''); },
            cancel: function () { endRecording(false); closeEmoji(false); },
            recording: function () { return !!rec; },
            setBusy: function (b) { busy = !!b; refresh(); }
        };
    }

    /* ------------------------------------------------------------ the player */
    var current = null;
    var BARS = 32;
    function player(file, load) {
        var total = Math.max(1000, Number(file.durationMs) || 0);
        var peakList = readPeaks(file, BARS);
        var wrap = mk('div', 'dwv');
        var btn = mk('button', 'dwv-btn', ICON.play); btn.type = 'button'; btn.setAttribute('aria-label', 'Play voice note');
        var mid = mk('div', 'dwv-mid'), wave = mk('div', 'dwv-wave'), knob = mk('div', 'dwv-knob'), bars = [];
        wave.setAttribute('role', 'slider'); wave.setAttribute('aria-label', 'Voice note position'); wave.tabIndex = 0;
        peakList.forEach(function (p) { var b = mk('span', 'dwv-b'); b.style.height = Math.max(12, p) + '%'; wave.appendChild(b); bars.push(b); });
        wave.appendChild(knob);
        var time = mk('span', 'dwv-time', mmss(total));
        mid.appendChild(wave); mid.appendChild(time);
        var speed = mk('button', 'dwv-speed', '1x'); speed.type = 'button'; speed.setAttribute('aria-label', 'Playback speed');
        wrap.appendChild(btn); wrap.appendChild(mid); wrap.appendChild(speed);
        var audio = null, rate = 1, loading = false, dragging = false, shown = 0;
        function paint(ms) {
            var p = Math.max(0, Math.min(1, ms / total)), k = Math.round(p * bars.length);
            for (var i = 0; i < bars.length; i++) bars[i].classList.toggle('on', i < k);
            knob.style.left = (p * 100) + '%'; shown = ms;
            time.textContent = mmss(ms > 0 ? ms : total);
        }
        function state(playing) {
            wrap.classList.toggle('playing', playing); btn.innerHTML = playing ? ICON.pause : ICON.play;
            btn.setAttribute('aria-label', playing ? 'Pause voice note' : 'Play voice note');
        }
        // loads the recording once; resolves with the audio element (or null when it cannot be played)
        function ensureAudio() {
            if (audio) return Promise.resolve(audio);
            if (loading) return loading;
            btn.disabled = true;
            loading = Promise.resolve(load(file.id)).then(function (url) {
                var a = new Audio(dwBlobUrl(url)); a.preload = 'auto'; a.playbackRate = rate;
                try { a.preservesPitch = true; a.webkitPreservesPitch = true; } catch (e) { /* older phones keep the default */ }
                a.addEventListener('play', function () { state(true); current = wrap._stop; });
                a.addEventListener('pause', function () { state(false); if (current === wrap._stop) current = null; });
                a.addEventListener('timeupdate', function () { if (!dragging) paint(Math.min(total, a.currentTime * 1000)); });
                a.addEventListener('ended', function () { state(false); paint(0); a.currentTime = 0; });
                a.addEventListener('error', function () { state(false); time.textContent = 'Could not play'; audio = null; });
                audio = a; return a;
            }).catch(function () { time.textContent = 'Could not play'; audio = null; return null; })
                .then(function (a) { loading = false; btn.disabled = false; return a; });
            return loading;
        }
        function toggle() {
            if (audio && !audio.paused) { audio.pause(); return; }
            if (current && current !== wrap._stop) current();
            ensureAudio().then(function (a) { if (a) { a.playbackRate = rate; return a.play(); } }).catch(function () { time.textContent = 'Could not play'; });
        }
        wrap._stop = function () { if (audio && !audio.paused) audio.pause(); };
        btn.addEventListener('click', toggle);
        speed.addEventListener('click', function () { rate = rate === 1 ? 1.5 : rate === 1.5 ? 2 : 1; speed.textContent = (rate === 1.5 ? '1.5' : rate) + 'x'; if (audio) audio.playbackRate = rate; });
        // drag the dot (or tap the bars) to move inside the voice note
        function frac(e) { var r = wave.getBoundingClientRect(); return Math.max(0, Math.min(1, (e.clientX - r.left) / Math.max(1, r.width))); }
        wave.addEventListener('pointerdown', function (e) {
            if (e.button > 0) return;
            dragging = true; try { wave.setPointerCapture(e.pointerId); } catch (x) { /* ignore */ }
            paint(frac(e) * total);
        });
        wave.addEventListener('pointermove', function (e) { if (dragging) paint(frac(e) * total); });
        function drop(e, ok) {
            if (!dragging) return; dragging = false;
            try { wave.releasePointerCapture(e.pointerId); } catch (x) { /* ignore */ }
            if (!ok) { paint(audio ? Math.min(total, audio.currentTime * 1000) : 0); return; }
            var ms = shown;
            ensureAudio().then(function (a) { if (a) { try { a.currentTime = ms / 1000; } catch (x) { /* ignore */ } } });
        }
        wave.addEventListener('pointerup', function (e) { drop(e, true); });
        wave.addEventListener('pointercancel', function (e) { drop(e, false); });
        wave.addEventListener('keydown', function (e) {
            if (e.key !== 'ArrowLeft' && e.key !== 'ArrowRight') return;
            e.preventDefault(); var ms = Math.max(0, Math.min(total, shown + (e.key === 'ArrowRight' ? 5000 : -5000))); paint(ms);
            ensureAudio().then(function (a) { if (a) a.currentTime = ms / 1000; });
        });
        paint(0);
        return wrap;
    }

    window.DWVoice = { composer: composer, player: player, closeEmoji: function () { var any = false; emoComposers.forEach(function (c) { if (c(false)) any = true; }); return any; }, isVoice: function (f) { return !!f && /^audio\//.test(f.type || f.contentType || ''); } };
})();
