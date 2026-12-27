#!/usr/bin/env node
/**
 * 校验 README.md 与 build.gradle.kts / 仓内目录结构的一致性，防止核心构建说明再次失真。
 */
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, "..");

const errors = [];

const readme = fs.readFileSync(path.join(REPO_ROOT, "README.md"), "utf8");
const gradle = fs.readFileSync(path.join(REPO_ROOT, "build.gradle.kts"), "utf8");

// 1) ABI filter consistency
const abiMatch = gradle.match(/abiFilters\(([^)]+)\)/);
if (abiMatch) {
    const abis = [...abiMatch[1].matchAll(/"([^"]+)"/g)].map((m) => m[1]);
    for (const abi of abis) {
        if (!readme.includes(abi)) {
            errors.push(`README.md missing ABI from build.gradle.kts: ${abi}`);
        }
    }
    if (!abis.includes("armeabi-v7a") && readme.includes("armeabi-v7a")) {
        errors.push("README.md still claims unsupported armeabi-v7a ABI");
    }
    if (!abis.includes("x86_64") && readme.includes("x86_64")) {
        errors.push("README.md still claims unsupported x86_64 ABI");
    }
}

// 2) Keystore filename consistency (hardcoded release.keystore, no keystore.path)
if (gradle.includes('rootProject.file("release.keystore")')) {
    if (!readme.includes("release.keystore")) {
        errors.push("README.md must document hardcoded release.keystore");
    }
    if (readme.includes("keystore.path=")) {
        errors.push("README.md still lists unused keystore.path= property");
    }
}

// 3) Default flavor alpha package suffix
if (/create\("alpha"\)\s*\{[^}]*isDefault\s*=\s*true/s.test(gradle)) {
    if (!readme.includes("com.github.metacubex.clash.alpha")) {
        errors.push("README.md must document default alpha package name com.github.metacubex.clash.alpha");
    }
}

// 4) Optional submodule SHA check when vendor/clash-verge-service-ipc is checked out
const ipcDir = path.join(REPO_ROOT, "clash-verge-rev/vendor/clash-verge-service-ipc");
if (fs.existsSync(path.join(ipcDir, ".git"))) {
    const sha = execFileSync("git", ["-C", ipcDir, "rev-parse", "--short", "HEAD"], {
        encoding: "utf8",
    }).trim();
    if (sha && !readme.includes(sha)) {
        errors.push(`README.md clash-verge-service-ipc SHA mismatch: actual HEAD is ${sha}`);
    }
}

if (errors.length > 0) {
    console.error("[check-docs-consistency] FAIL:\n" + errors.map((e) => `  - ${e}`).join("\n"));
    process.exit(1);
}
console.log("[check-docs-consistency] PASS");
