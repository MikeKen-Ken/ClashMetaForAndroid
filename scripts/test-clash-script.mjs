import test from "node:test";
import assert from "node:assert/strict";
import path from "node:path";
import {
    REPO_ROOT,
    auditConfigObject,
    buildMockSubscriptionConfig,
    loadYamlFile,
    renderConfigWithScript,
} from "./audit-dns-config.mjs";

async function renderWithOverrides(overrides = {}, mutateMock = null) {
    const baseCfg = await loadYamlFile(path.join(REPO_ROOT, "config/new-clash-config.yaml"));
    const mockCfg = buildMockSubscriptionConfig(baseCfg);
    if (typeof mutateMock === "function") {
        mutateMock(mockCfg);
    }
    const transform = (src) => {
        let out = src;
        for (const [key, value] of Object.entries(overrides)) {
            const re = new RegExp(`(const\\s+${key}\\s*=\\s*)[^;]+;`);
            assert.match(out, re, `Expected constant ${key} in custom-clash-script.js`);
            out = out.replace(re, `$1${JSON.stringify(value)};`);
        }
        return out;
    };
    return renderConfigWithScript(mockCfg, path.join(REPO_ROOT, "config/custom-clash-script.js"), transform);
}

test("default output keeps 30 rule-providers, raw.githubusercontent.com URLs, and zero regression", async () => {
    const { config } = await renderWithOverrides();
    const providers = Object.entries(config["rule-providers"]);
    assert.equal(providers.length, 30);

    for (const [name, p] of providers) {
        assert.equal(p.type, "http", name);
        assert.ok(p.url.startsWith("https://raw.githubusercontent.com/"), `${name}: ${p.url}`);
    }

    assert.equal(
        config["rule-providers"].ads.url,
        "https://raw.githubusercontent.com/MikeKen-Ken/custome-rule/release/ads.mrs"
    );
    assert.equal(
        config["rule-providers"].google.url,
        "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo/geosite/google.mrs"
    );
    assert.equal(
        config["rule-providers"].cnip.url,
        "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/mrs/cn.mrs"
    );
    assert.ok(!config.rules.some((r) => r.includes("TAILSCALE")));
    assert.ok(config.rules.includes("AND,((NETWORK,UDP),(DST-PORT,443)),REJECT"));
    assert.ok(config.rules.includes("AND,((NETWORK,UDP),(DST-PORT,443),(RULE-SET,google)),REJECT"));
});

test("jsdelivr mirror mode rewrites all 30 URLs to cdn.jsdelivr.net/gh/<owner>/<repo>@<branch>/...", async () => {
    const { config } = await renderWithOverrides({ RULE_PROVIDER_MIRROR_MODE: "jsdelivr" });
    assert.equal(
        config["rule-providers"].ads.url,
        "https://cdn.jsdelivr.net/gh/MikeKen-Ken/custome-rule@release/ads.mrs"
    );
    assert.equal(
        config["rule-providers"].google.url,
        "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@meta/geo/geosite/google.mrs"
    );
    assert.equal(
        config["rule-providers"].cnip.url,
        "https://cdn.jsdelivr.net/gh/Loyalsoldier/geoip@release/mrs/cn.mrs"
    );
    for (const [name, p] of Object.entries(config["rule-providers"])) {
        assert.ok(p.url.startsWith("https://cdn.jsdelivr.net/gh/"), `${name}: ${p.url}`);
    }
});

test("custom mirror mode supports both raw proxy prefix and jsDelivr-compatible /gh mirror", async () => {
    const proxyRes = await renderWithOverrides({
        RULE_PROVIDER_MIRROR_MODE: "custom",
        RULE_PROVIDER_CUSTOM_MIRROR_PREFIX: "https://mirror.example.com/",
    });
    assert.equal(
        proxyRes.config["rule-providers"].ai.url,
        "https://mirror.example.com/https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo/geosite/category-ai-!cn.mrs"
    );

    const ghRes = await renderWithOverrides({
        RULE_PROVIDER_MIRROR_MODE: "custom",
        RULE_PROVIDER_CUSTOM_MIRROR_PREFIX: "https://fastly.jsdelivr.net/gh",
    });
    assert.equal(
        ghRes.config["rule-providers"].cnip.url,
        "https://fastly.jsdelivr.net/gh/Loyalsoldier/geoip@release/mrs/cn.mrs"
    );
});

test("ENABLE_TAILSCALE_COEXIST prepends IPv4/IPv6 rules, strips conflicting 100.64.0.0/10 DIRECT, and passes audit when TAILSCALE exists", async () => {
    const { config, logs } = await renderWithOverrides(
        { ENABLE_TAILSCALE_COEXIST: true },
        (mock) => {
            mock.proxies.push({
                name: "TAILSCALE",
                type: "tailscale",
                hostname: "test-node",
                "auth-key": "REPLACE_WITH_YOUR_TAILSCALE_AUTH_KEY",
            });
        }
    );
    assert.equal(config.rules[0], "IP-CIDR,100.64.0.0/10,TAILSCALE,no-resolve");
    assert.equal(config.rules[1], "IP-CIDR6,fd7a:115c:a1e0::/48,TAILSCALE,no-resolve");
    assert.ok(!config.rules.some((r) => /^IP-CIDR,100\.64\.0\.0\/10,DIRECT/i.test(r)));
    assert.ok(!logs.some((l) => l.level === "warn" && String(l.args[0]).includes("TAILSCALE")));

    const report = auditConfigObject(config, "tailscale-coexist");
    assert.equal(report.counts.Error, 0, JSON.stringify(report.findings));
    assert.equal(report.counts.High, 0, JSON.stringify(report.findings));
});

test("ENABLE_TAILSCALE_COEXIST removes conflicting LOCAL_TEST_RULES 100.64.0.0/10,DIRECT and strips dialer-proxy in builtin mode", async () => {
    const baseCfg = await loadYamlFile(path.join(REPO_ROOT, "config/new-clash-config.yaml"));
    const mockCfg = buildMockSubscriptionConfig(baseCfg);
    mockCfg.proxies.push({
        name: "TAILSCALE",
        type: "tailscale",
        hostname: "test-node",
        "dialer-proxy": "Auto",
    });

    const { config, logs } = renderConfigWithScript(
        mockCfg,
        path.join(REPO_ROOT, "config/custom-clash-script.js"),
        (src) =>
            src
                .replace(
                    /(const\s+ENABLE_TAILSCALE_COEXIST\s*=\s*)[^;]+;/,
                    "$1true;"
                )
                .replace(
                    /const LOCAL_TEST_RULES = \[[\s\S]*?\];/,
                    'const LOCAL_TEST_RULES = [{ type: "IP-CIDR", pattern: "100.64.0.0/10", target: "DIRECT", noResolve: true }, { type: "IP-CIDR6", pattern: "fd7a:115c:a1e0::/48", target: "Direct", noResolve: true }];'
                )
    );
    assert.equal(config.rules[0], "IP-CIDR,100.64.0.0/10,TAILSCALE,no-resolve");
    assert.equal(config.rules[1], "IP-CIDR6,fd7a:115c:a1e0::/48,TAILSCALE,no-resolve");
    assert.ok(!config.rules.some((r) => /100\.64\.0\.0\/10,(?:DIRECT|Direct)/i.test(r)));
    assert.ok(!config.rules.some((r) => /fd7a:115c:a1e0::\/48,(?:DIRECT|Direct)/i.test(r)));
    const tsProxy = config.proxies.find((p) => p.name === "TAILSCALE");
    assert.equal(tsProxy["dialer-proxy"], undefined);
    assert.ok(logs.some((l) => l.level === "warn" && String(l.args[0]).includes("dialer-proxy")));

    const report = auditConfigObject(config, "tailscale-builtin-stripped-dialer-proxy");
    assert.equal(report.counts.Error, 0, JSON.stringify(report.findings));
    assert.equal(report.counts.High, 0, JSON.stringify(report.findings));
});

test("TAILSCALE_MODE desktop-official excludes LAN/Tailscale in TUN & sniffer, prepends process DIRECT rules, strips TAILSCALE outbound rules", async () => {
    const baseCfg = await loadYamlFile(path.join(REPO_ROOT, "config/new-clash-config.yaml"));
    const mockCfg = buildMockSubscriptionConfig(baseCfg);
    mockCfg.tun["route-exclude-address"] = ["192.168.0.0/16"];
    mockCfg.sniffer["skip-dst-address"] = ["192.168.0.0/16"];

    const { config, logs } = renderConfigWithScript(
        mockCfg,
        path.join(REPO_ROOT, "config/custom-clash-script.js"),
        (src) =>
            src
                .replace(/(const\s+ENABLE_TAILSCALE_COEXIST\s*=\s*)[^;]+;/, "$1true;")
                .replace(/(const\s+TAILSCALE_MODE\s*=\s*)[^;]+;/, '$1"desktop-official";')
                .replace(
                    /const LOCAL_TEST_RULES = \[[\s\S]*?\];/,
                    'const LOCAL_TEST_RULES = [{ type: "IP-CIDR", pattern: "100.64.0.0/10", target: "TAILSCALE", noResolve: true }];'
                )
    );
    assert.deepEqual([...config.rules.slice(0, 5)], [
        "PROCESS-NAME,tailscale.exe,DIRECT",
        "PROCESS-NAME,tailscaled.exe,DIRECT",
        "PROCESS-NAME,tailscale-ipn.exe,DIRECT",
        "IP-CIDR,100.64.0.0/10,DIRECT,no-resolve",
        "IP-CIDR6,fd7a:115c:a1e0::/48,DIRECT,no-resolve",
    ]);
    assert.ok(!config.rules.some((r) => r.includes(",TAILSCALE")));
    assert.ok(config.tun["route-exclude-address"].includes("192.168.0.0/16"));
    assert.ok(config.tun["route-exclude-address"].includes("100.64.0.0/10"));
    assert.ok(config.tun["route-exclude-address"].includes("fd7a:115c:a1e0::/48"));
    assert.ok(config.sniffer["skip-dst-address"].includes("100.64.0.0/10"));
    assert.ok(config.sniffer["skip-dst-address"].includes("fd7a:115c:a1e0::/48"));
    assert.deepEqual([...config.dns["nameserver-policy"]["+.ts.net"]], ["100.100.100.100#DIRECT"]);
    assert.ok(!logs.some((l) => l.level === "warn" && String(l.args[0]).includes("未在 proxies")));

    const report = auditConfigObject(config, "tailscale-desktop-official");
    assert.equal(report.counts.Error, 0, JSON.stringify(report.findings));
    assert.equal(report.counts.High, 0, JSON.stringify(report.findings));
});

test("new-clash-config.yaml excludes Tailscale CGNAT/ULA, preserves 192.168.0.0/16 LAN, and bypasses fake-ip for Tailscale domains", async () => {
    const baseCfg = await loadYamlFile(path.join(REPO_ROOT, "config/new-clash-config.yaml"));
    for (const cidr of ["192.168.0.0/16", "100.64.0.0/10", "fd7a:115c:a1e0::/48"]) {
        assert.ok(baseCfg.tun["route-exclude-address"].includes(cidr), `tun missing ${cidr}`);
        assert.ok(baseCfg.sniffer["skip-dst-address"].includes(cidr), `sniffer missing ${cidr}`);
    }
    for (const entry of [
        "DOMAIN-SUFFIX,ts.net,real-ip",
        "DOMAIN-SUFFIX,tailscale.com,real-ip",
        "DOMAIN-SUFFIX,tailscale.io,real-ip",
    ]) {
        assert.ok(baseCfg.dns["fake-ip-filter"].includes(entry), `fake-ip-filter missing ${entry}`);
    }
});

test("type tailscale proxies are excluded from auto-seeded Auto, Google, and Download-Auto groups", async () => {
    const baseCfg = await loadYamlFile(path.join(REPO_ROOT, "config/new-clash-config.yaml"));
    const mockCfg = buildMockSubscriptionConfig(baseCfg);
    mockCfg.proxies.push({
        name: "TAILSCALE",
        type: "tailscale",
        hostname: "android-node",
        "auth-key": "REPLACE_WITH_YOUR_TAILSCALE_AUTH_KEY",
    });
    delete mockCfg["proxy-groups"];

    const { config } = renderConfigWithScript(
        mockCfg,
        path.join(REPO_ROOT, "config/custom-clash-script.js"),
        (src) => src.replace(/(const\s+ENABLE_TAILSCALE_COEXIST\s*=\s*)[^;]+;/, "$1true;")
    );
    for (const groupName of ["Auto", "Google", "Download-Auto"]) {
        const group = config["proxy-groups"].find((g) => g.name === groupName);
        assert.ok(group, `Expected group ${groupName}`);
        assert.ok(
            !(group.proxies || []).includes("TAILSCALE"),
            `${groupName} must not include TAILSCALE outbound`
        );
    }
    assert.equal(config.rules[0], "IP-CIDR,100.64.0.0/10,TAILSCALE,no-resolve");
    const report = auditConfigObject(config, "tailscale-excluded-from-groups");
    assert.equal(report.counts.Error, 0, JSON.stringify(report.findings));
    assert.equal(report.counts.High, 0, JSON.stringify(report.findings));

    // Also ensure TAILSCALE listed explicitly in a pre-existing group's proxies is stripped from Auto/Google/Download-Auto.
    const preGroupCfg = buildMockSubscriptionConfig(baseCfg);
    preGroupCfg.proxies.push({ name: "TAILSCALE", type: "tailscale", hostname: "android-node" });
    preGroupCfg["proxy-groups"][0].proxies.push("TAILSCALE");
    const { config: preRendered } = renderConfigWithScript(
        preGroupCfg,
        path.join(REPO_ROOT, "config/custom-clash-script.js"),
        (src) => src.replace(/(const\s+ENABLE_TAILSCALE_COEXIST\s*=\s*)[^;]+;/, "$1true;")
    );
    for (const groupName of ["Auto", "Google", "Download-Auto"]) {
        const group = preRendered["proxy-groups"].find((g) => g.name === groupName);
        assert.ok(group, `Expected group ${groupName}`);
        assert.ok(
            !(group.proxies || []).includes("TAILSCALE"),
            `pre-existing ${groupName} must not retain TAILSCALE outbound`
        );
    }
});

test("ALLOW_PROXY_QUIC_RULESETS and ALLOW_PROXY_QUIC_DOMAINS allow granular UDP/443 pass-through", async () => {
    const { config } = await renderWithOverrides({
        ALLOW_PROXY_QUIC_RULESETS: ["google", "telegram"],
        ALLOW_PROXY_QUIC_DOMAINS: ["+.example.com", "foo.bar"],
    });
    assert.ok(!config.rules.some((r) => r.includes("(RULE-SET,google)") && r.endsWith(",REJECT")));
    assert.ok(!config.rules.some((r) => r.includes("(RULE-SET,telegram)") && r.endsWith(",REJECT")));
    assert.ok(config.rules.includes("RULE-SET,google,Google"));
    assert.ok(config.rules.includes("RULE-SET,telegram,Download"));
    assert.ok(
        config.rules.includes(
            "AND,((NETWORK,UDP),(DST-PORT,443),(NOT,((DOMAIN-SUFFIX,example.com))),(NOT,((DOMAIN-SUFFIX,foo.bar))),(RULE-SET,ai)),REJECT"
        )
    );
    assert.ok(
        config.rules.includes(
            "AND,((NETWORK,UDP),(DST-PORT,443),(NOT,((DOMAIN-SUFFIX,example.com))),(NOT,((DOMAIN-SUFFIX,foo.bar)))),REJECT"
        )
    );

    const report = auditConfigObject(config, "granular-quic");
    assert.equal(report.counts.Error, 0, JSON.stringify(report.findings));
    assert.equal(report.counts.High, 0, JSON.stringify(report.findings));
});

test("all ipcidr rule-providers are referenced with no-resolve in every rule", async () => {
    const { config } = await renderWithOverrides();
    const ipCidrSets = Object.entries(config["rule-providers"])
        .filter(([, p]) => p.behavior === "ipcidr")
        .map(([name]) => name);
    assert.ok(ipCidrSets.length >= 4, `Expected >=4 ipcidr sets, got ${ipCidrSets.join(",")}`);

    for (const setName of ipCidrSets) {
        const matches = config.rules.filter((r) => r.includes(`RULE-SET,${setName}`));
        assert.ok(matches.length > 0, `ipcidr rule-set ${setName} should be referenced`);
        for (const rule of matches) {
            assert.match(rule, new RegExp(`RULE-SET,${setName},(?:[^,)]+,)?no-resolve`), rule);
        }
    }
});

test("ENABLE_TAILSCALE_COEXIST builtin mode warns and skips injecting rules when TAILSCALE target is missing", async () => {
    const { config, logs } = await renderWithOverrides({
        ENABLE_TAILSCALE_COEXIST: true,
    });
    assert.ok(
        !config.rules.some((r) => r.includes(",TAILSCALE,")),
        "must not inject dangling TAILSCALE rules when proxy/group is absent"
    );
    assert.ok(
        logs.some((l) => l.level === "warn" && String(l.args[0]).includes("已跳过 Tailscale 规则注入")),
        "expected warning log when TAILSCALE target is missing"
    );
    const report = auditConfigObject(config, "tailscale-missing-target");
    assert.equal(report.counts.Error, 0, JSON.stringify(report.findings));
    assert.equal(report.counts.High, 0, JSON.stringify(report.findings));
});

test("TARGET_PLATFORM reorders c-proc-rej after ads and trims platform-irrelevant process rule sets", async () => {
    const { config: defaultCfg } = await renderWithOverrides({});
    const adsIdx = defaultCfg.rules.indexOf("RULE-SET,ads,REJECT");
    const procRejIdx = defaultCfg.rules.indexOf("RULE-SET,c-proc-rej,REJECT");
    assert.ok(adsIdx >= 0 && procRejIdx > adsIdx, "c-proc-rej must follow high-hit domain ads rule");

    const { config: androidCfg } = await renderWithOverrides({ TARGET_PLATFORM: "android" });
    assert.ok(!androidCfg.rules.some((r) => r.includes("RULE-SET,c-proc-rej")));
    assert.ok(androidCfg.rules.some((r) => r.includes("RULE-SET,c-proc-wl-dir")));

    const { config: desktopCfg } = await renderWithOverrides({ TARGET_PLATFORM: "desktop" });
    assert.ok(!desktopCfg.rules.some((r) => r.includes("RULE-SET,c-proc-wl-dir")));
    assert.ok(desktopCfg.rules.some((r) => r.includes("RULE-SET,c-proc-rej")));
});
