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

function makeCleanRenderedConfig() {
    return {
        dns: {
            enable: true,
            "enhanced-mode": "fake-ip",
            "respect-rules": true,
            "prefer-h3": false,
            "default-nameserver": ["tls://223.5.5.5:853", "https://223.5.5.5/dns-query"],
            "proxy-server-nameserver": ["https://223.5.5.5/dns-query"],
            nameserver: ["https://1.1.1.1/dns-query", "tls://1.0.0.1:853"],
            "direct-nameserver": ["https://223.5.5.5/dns-query"],
            "nameserver-policy": {
                "rule-set:c-pxy,c-jp,google,ai": ["https://1.1.1.1/dns-query"],
                "rule-set:cn,private": ["https://223.5.5.5/dns-query#DIRECT"],
            },
        },
        "proxy-groups": [
            { name: "Auto", type: "select", proxies: ["DIRECT"] },
            { name: "Direct", type: "select", proxies: ["DIRECT"] },
        ],
        "rule-providers": {
            "c-pxy": { type: "http", behavior: "domain" },
            "c-jp": { type: "http", behavior: "domain" },
            google: { type: "http", behavior: "domain" },
            ai: { type: "http", behavior: "domain" },
            cn: { type: "http", behavior: "domain" },
            private: { type: "http", behavior: "domain" },
            privateip: { type: "http", behavior: "ipcidr" },
        },
        rules: [
            "RULE-SET,private,Direct",
            "RULE-SET,privateip,Direct,no-resolve",
            "AND,((NETWORK,UDP),(DST-PORT,443),(RULE-SET,privateip,no-resolve)),REJECT",
            "IP-CIDR,10.0.0.0/8,Direct,no-resolve",
            "MATCH,Auto",
        ],
    };
}

test("positive: current repo template passes with 0 Error and 0 High", async () => {
    const baseCfg = await loadYamlFile(path.join(REPO_ROOT, "config/new-clash-config.yaml"));
    const report = auditConfigObject(baseCfg, "new-clash-config.yaml");
    assert.equal(report.counts.Error, 0, JSON.stringify(report.findings));
    assert.equal(report.counts.High, 0, JSON.stringify(report.findings));
    assert.equal(report.ok, true);
});

test("positive: rendered template + custom-clash-script passes with 0 Error and 0 High", async () => {
    const baseCfg = await loadYamlFile(path.join(REPO_ROOT, "config/new-clash-config.yaml"));
    const { config: rendered } = renderConfigWithScript(buildMockSubscriptionConfig(baseCfg));
    const report = auditConfigObject(rendered, "rendered");
    assert.equal(report.counts.Error, 0, JSON.stringify(report.findings));
    assert.equal(report.counts.High, 0, JSON.stringify(report.findings));
    assert.equal(report.ok, true);
});

test("negative 1: dns.enable false is Error", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.dns.enable = false;
    const report = auditConfigObject(cfg);
    assert.ok(report.findings.some((f) => f.severity === "Error" && f.code === "dns-disabled"));
    assert.equal(report.ok, false);
});

test("negative 2: respect-rules without proxy-server-nameserver is Error", () => {
    const cfg = makeCleanRenderedConfig();
    delete cfg.dns["proxy-server-nameserver"];
    const report = auditConfigObject(cfg);
    assert.ok(report.findings.some((f) => f.severity === "Error" && f.code === "respect-rules-missing-proxy-ns"));
    assert.equal(report.ok, false);
});

test("negative 3: respect-rules + prefer-h3 deadlock is Error", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.dns["prefer-h3"] = true;
    const report = auditConfigObject(cfg);
    assert.ok(report.findings.some((f) => f.severity === "Error" && f.code === "respect-rules-prefer-h3-deadlock"));
    assert.equal(report.ok, false);
});

test("negative 4: default-nameserver containing domain hostname is Error", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.dns["default-nameserver"] = ["https://dns.alidns.com/dns-query", "dns.google"];
    const report = auditConfigObject(cfg);
    const hits = report.findings.filter((f) => f.severity === "Error" && f.code === "default-nameserver-non-ip");
    assert.equal(hits.length, 2);
});

test("negative 5: DNS key typos are Errors", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.dns["nameserver-police"] = {};
    cfg.dns["respect-rule"] = true;
    cfg.dns["fake-ip-fliter"] = [];
    cfg.dns["proxy-server-nameservers"] = [];
    cfg.dns["direct-nameservers"] = [];
    const report = auditConfigObject(cfg);
    const hits = report.findings.filter((f) => f.severity === "Error" && f.code === "dns-key-typo");
    assert.equal(hits.length, 5);
});

test("negative 6: undefined RULE-SET in top-level and compound AND rule is Error", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.rules.push("RULE-SET,ghost-set,Auto");
    cfg.rules.push("AND,((NETWORK,UDP),(DST-PORT,443),(RULE-SET,ghost-udp)),REJECT");
    const report = auditConfigObject(cfg);
    const hits = report.findings.filter((f) => f.severity === "Error" && f.code === "rule-undefined-ruleset");
    assert.equal(hits.length, 2);
});

test("negative 7: nonexistent policy group target is Error", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.rules.push("DOMAIN-SUFFIX,example.com,NoSuchGroup");
    const report = auditConfigObject(cfg);
    assert.ok(report.findings.some((f) => f.severity === "Error" && f.code === "rule-missing-target"));
});

test("negative 8: IP-CIDR / IP-CIDR6 / GEOIP / IP-ASN / IP-SUFFIX missing no-resolve is High", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.rules.push(
        "IP-CIDR,1.1.1.0/24,Direct",
        "IP-CIDR6,2001:db8::/32,Direct",
        "GEOIP,CN,Direct",
        "IP-ASN,13335,Auto",
        "IP-SUFFIX,8.8.8.8/32,Auto"
    );
    const report = auditConfigObject(cfg);
    const hits = report.findings.filter((f) => f.severity === "High" && f.code === "ip-rule-missing-no-resolve");
    assert.equal(hits.length, 5);
});

test("negative 9: ipcidr RULE-SET missing no-resolve (top-level & nested) is High", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.rules.push("RULE-SET,privateip,Direct");
    cfg.rules.push("AND,((NETWORK,UDP),(DST-PORT,443),(RULE-SET,privateip)),REJECT");
    const report = auditConfigObject(cfg);
    const hits = report.findings.filter(
        (f) => f.severity === "High" && f.code === "ipcidr-ruleset-missing-no-resolve"
    );
    assert.equal(hits.length, 2);
});

test("negative 10: nameserver-policy routing proxy ruleset to domestic/plaintext DNS is High", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.dns["nameserver-policy"]["rule-set:c-pxy,ai"] = ["https://223.5.5.5/dns-query#DIRECT"];
    cfg.dns["nameserver-policy"]["geosite:geolocation-!cn"] = ["119.29.29.29"];
    const report = auditConfigObject(cfg);
    const hits = report.findings.filter(
        (f) => f.severity === "High" && f.code === "policy-proxy-to-domestic-dns"
    );
    assert.equal(hits.length, 2);
});

test("negative 11: plaintext IP in nameserver is High", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.dns.nameserver = ["1.1.1.1", "udp://8.8.8.8:53", "https://9.9.9.9/dns-query"];
    const report = auditConfigObject(cfg);
    const hits = report.findings.filter((f) => f.severity === "High" && f.code === "nameserver-plaintext-ip");
    assert.equal(hits.length, 2);
});

test("warn: non-empty fallback emits Warn without blocking", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.dns.fallback = ["https://8.8.8.8/dns-query"];
    const report = auditConfigObject(cfg);
    assert.equal(report.counts.Error, 0);
    assert.equal(report.counts.High, 0);
    assert.equal(report.counts.Warn, 1);
    assert.equal(report.ok, true);
});

test("negative 12: type tailscale outbound with dialer-proxy is Error", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.proxies = [
        { name: "TAILSCALE", type: "tailscale", hostname: "android", "dialer-proxy": "Auto" },
    ];
    const report = auditConfigObject(cfg);
    assert.ok(
        report.findings.some(
            (f) => f.severity === "Error" && f.code === "tailscale-dialer-proxy-forbidden"
        )
    );
    assert.equal(report.ok, false);
});

test("negative 13: undefined rule-set in nameserver-policy is Error", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.dns["nameserver-policy"]["rule-set:nonexistent-set"] = ["https://1.1.1.1/dns-query"];
    const report = auditConfigObject(cfg);
    assert.ok(
        report.findings.some(
            (f) => f.severity === "Error" && f.code === "policy-undefined-ruleset"
        )
    );
    assert.equal(report.ok, false);
});

test("negative 14: nameserver-policy violating RULE_PIPELINE precedence is High", () => {
    const cfg = makeCleanRenderedConfig();
    cfg["rule-providers"]["c-wl-dir"] = { behavior: "domain" };
    cfg["rule-providers"]["c-dir"] = { behavior: "domain" };
    cfg["rule-providers"].container = { behavior: "domain" };
    cfg.dns["nameserver-policy"] = {
        "rule-set:c-pxy,google": ["https://1.1.1.1/dns-query"],
        "rule-set:c-wl-dir,c-dir,cn": ["https://223.5.5.5/dns-query#DIRECT"],
    };
    const report = auditConfigObject(cfg);
    const hits = report.findings.filter(
        (f) => f.severity === "High" && f.code === "policy-order-mismatch"
    );
    assert.ok(hits.length >= 2, JSON.stringify(report.findings));
    assert.equal(report.ok, false);
});

test("negative 15: fake-ip-filter-mode rule requires real-ip or fake-ip suffix", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.dns["fake-ip-filter-mode"] = "rule";
    cfg.dns["fake-ip-filter"] = [
        "DOMAIN-SUFFIX,example.com",
        "DOMAIN-SUFFIX,ok.example.com,real-ip",
    ];
    const report = auditConfigObject(cfg);
    const hits = report.findings.filter(
        (f) => f.severity === "Error" && f.code === "fake-ip-filter-invalid-action"
    );
    assert.equal(hits.length, 1);
    assert.equal(report.ok, false);
});

test("warn: desktop-official Tailscale rules without +.ts.net nameserver-policy emits Warn", () => {
    const cfg = makeCleanRenderedConfig();
    cfg.dns["fake-ip-filter"] = ["DOMAIN-SUFFIX,ts.net,real-ip", "MATCH,fake-ip"];
    cfg.rules = ["IP-CIDR,100.64.0.0/10,DIRECT,no-resolve", "MATCH,DIRECT"];
    const report = auditConfigObject(cfg);
    assert.ok(
        report.findings.some(
            (f) => f.severity === "Warn" && f.code === "tailscale-missing-magicdns-policy"
        )
    );
    assert.equal(report.ok, true);
});
