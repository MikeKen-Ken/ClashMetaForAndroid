// 订阅合并脚本：每次点击「合并」或自动更新合并时执行
// sources: Array<{ uid: string, name: string, desc: string, proxies: Array<Record<string, any>> }>
// helpers: { resolveFlag, resolveRegionFlag, isoCodeToFlag, isValidProxyNode, isUdpSupportedProxy, buildName, ensureUniqueName, sanitizeProxy }
// 返回值: 合并后的代理节点数组（直接改这里即可适配新订阅，无需重新打包）

function main(sources, helpers) {
  const result = [];
  const usedNames = new Set();

  for (const source of sources) {
    const counters = new Map();
    let kept = 0;
    let dropped = 0;

    for (const rawProxy of source.proxies) {
      if (!helpers.isValidProxyNode(rawProxy)) {
        continue;
      }

      // 地区识别：中文关键字 → 行首国旗 → 严格两位 ISO 前缀（如 NL-Haarlem-...）
      // 若后续有特殊格式的新订阅，可在此按 source.name 或 rawProxy.name 自定义规则
      const flag = helpers.resolveFlag(rawProxy.name);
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
