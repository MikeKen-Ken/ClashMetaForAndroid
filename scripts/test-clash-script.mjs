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

test("ENABLE_TAILSCALE_COEXIST removes conflicting LOCAL_TEST_RULES 100.64.0.0/10,DIRECT", async () => {
    const baseCfg = await loadYamlFile(path.join(REPO_ROOT, "config/new-clash-config.yaml"));
    const mockCfg = buildMockSubscriptionConfig(baseCfg);
    mockCfg.proxies.push({ name: "TAILSCALE", type: "tailscale", hostname: "test-node" });

    const { config } = renderConfigWithScript(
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
                    'const LOCAL_TEST_RULES = [{ type: "IP-CIDR", pattern: "100.64.0.0/10", target: "DIRECT", noResolve: true }];'
                )
    );
    assert.equal(config.rules[0], "IP-CIDR,100.64.0.0/10,TAILSCALE,no-resolve");
    assert.equal(config.rules[1], "IP-CIDR6,fd7a:115c:a1e0::/48,TAILSCALE,no-resolve");
    assert.ok(!config.rules.some((r) => /100\.64\.0\.0\/10,DIRECT/i.test(r)));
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
