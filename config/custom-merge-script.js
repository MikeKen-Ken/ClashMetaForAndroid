// 订阅合并脚本：每次点击「合并」或自动更新合并时执行
// sources: Array<{ uid: string, name: string, desc: string, proxies: Array<Record<string, any>> }>
// helpers: { resolveFlag, resolveRegionFlag, isoCodeToFlag, isValidProxyNode, isUdpSupportedProxy, buildName, ensureUniqueName, sanitizeProxy }
// 返回值: 合并后的代理节点数组（直接改这里即可适配新订阅，无需重新打包）

function extractExitFlagEmoji(rawName) {
  if (typeof rawName !== "string" || !rawName) {
    return null;
  }
  let lastFlag = null;
  const len = rawName.length;
  for (let i = 0; i < len; ) {
    const cp1 = rawName.codePointAt(i);
    const step1 = cp1 > 0xffff ? 2 : 1;
    if (cp1 >= 0x1f1e6 && cp1 <= 0x1f1ff && i + step1 < len) {
      const cp2 = rawName.codePointAt(i + step1);
      if (cp2 >= 0x1f1e6 && cp2 <= 0x1f1ff) {
        const step2 = cp2 > 0xffff ? 2 : 1;
        lastFlag = rawName.slice(i, i + step1 + step2);
        i += step1 + step2;
        continue;
      }
    }
    i += step1;
  }
  return lastFlag;
}

const ENGLISH_REGION_FALLBACKS = [
  [/\b(?:Japan|Tokyo|Osaka|Nagoya|Fukuoka|Sapporo)\b/i, "🇯🇵"],
  [/\b(?:Singapore)\b/i, "🇸🇬"],
  [/\b(?:United\s*States|USA|America|Los\s*Angeles|Seattle|San\s*Jose|Silicon\s*Valley|New\s*York|Dallas|Chicago|Miami)\b/i, "🇺🇸"],
  [/\b(?:Taiwan|Taipei|Kaohsiung|Taichung)\b/i, "🇹🇼"],
  [/\b(?:Korea|Seoul|Busan)\b/i, "🇰🇷"],
  [/\b(?:Hong\s*Kong)\b/i, "🇭🇰"],
  [/\b(?:Macau|Macao)\b/i, "🇲🇴"],
  [/\b(?:Germany|Frankfurt|Berlin|Munich)\b/i, "🇩🇪"],
  [/\b(?:United\s*Kingdom|Britain|London|Manchester)\b/i, "🇬🇧"],
  [/\b(?:France|Paris|Marseille)\b/i, "🇫🇷"],
  [/\b(?:Netherlands|Amsterdam|Haarlem)\b/i, "🇳🇱"],
  [/\b(?:Canada|Toronto|Vancouver|Montreal)\b/i, "🇨🇦"],
  [/\b(?:Australia|Sydney|Melbourne)\b/i, "🇦🇺"],
  [/\b(?:India|Mumbai|Chennai)\b/i, "🇮🇳"],
  [/\b(?:Turkey|Türkiye|Istanbul)\b/i, "🇹🇷"],
  [/\b(?:Russia|Moscow)\b/i, "🇷🇺"],
  [/\b(?:Malaysia|Kuala\s*Lumpur)\b/i, "🇲🇾"],
  [/\b(?:Thailand|Bangkok)\b/i, "🇹🇭"],
  [/\b(?:Vietnam|Hanoi|Ho\s*Chi\s*Minh)\b/i, "🇻🇳"],
  [/\b(?:Philippines|Manila)\b/i, "🇵🇭"],
  [/\b(?:Indonesia|Jakarta)\b/i, "🇮🇩"],
  [/\b(?:Brazil|S[aã]o\s*Paulo)\b/i, "🇧🇷"],
  [/\b(?:Dubai|UAE|Emirates)\b/i, "🇦🇪"],
  [/\b(?:Spain|Madrid|Barcelona)\b/i, "🇪🇸"],
  [/\b(?:Italy|Milan|Rome)\b/i, "🇮🇹"],
  [/\b(?:Switzerland|Zurich|Geneva)\b/i, "🇨🇭"],
];

function resolveEnglishRegionFlag(rawName) {
  if (typeof rawName !== "string" || !rawName) {
    return null;
  }
  for (const [re, flag] of ENGLISH_REGION_FALLBACKS) {
    if (re.test(rawName)) {
      return flag;
    }
  }
  return null;
}

function main(sources, helpers) {
  const result = [];
  const usedNames = new Set();
  const safeSources = Array.isArray(sources) ? sources : [];

  for (const source of safeSources) {
    if (!source) continue;
    const proxies = Array.isArray(source.proxies) ? source.proxies : [];
    const counters = new Map();
    let kept = 0;
    let dropped = 0;

    for (const rawProxy of proxies) {
      if (!helpers.isValidProxyNode(rawProxy)) {
        continue;
      }

      // 地区识别优先级：最后一个国旗 emoji（中转落地地区，防止「🇨🇳➡️🇯🇵 深圳-东京」误判为 🇨🇳）
      // → helpers.resolveFlag（中文关键字 / 行首国旗 / ISO 前缀） → 常见英文国家/城市名兜底
      const flag =
        extractExitFlagEmoji(rawProxy.name) ||
        helpers.resolveFlag(rawProxy.name) ||
        resolveEnglishRegionFlag(rawProxy.name);
      if (!flag) {
        dropped += 1;
        continue;
      }

      const index = (counters.get(flag) || 0) + 1;
      counters.set(flag, index);
      const name = helpers.ensureUniqueName(
        helpers.buildName(flag, source.name, index),
        usedNames,
      );

      // 自动清洗 http/socks5 中 "null" / "None" 等无效占位凭据
      result.push(helpers.sanitizeProxy(rawProxy, name));
      kept += 1;
    }

    if (dropped > 0) {
      console.warn(`[${source.name}] 保留 ${kept} 个节点，跳过 ${dropped} 个未识别地区节点`);
    } else {
      console.info(`[${source.name}] 保留 ${kept} 个节点`);
    }
  }

  return result;
}
