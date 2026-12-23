import assert from "node:assert/strict";
import { readFile, readdir } from "node:fs/promises";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const repositoryRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

/** The versions every document must agree with, read from the build rather than restated here. */
async function authoritativeVersions() {
  const properties = await readFile(path.join(repositoryRoot, "gradle.properties"), "utf8");
  const read = (key) => {
    const match = properties.match(new RegExp(`^${key}\\s*=\\s*(\\d+\\.\\d+\\.\\d+)`, "m"));
    assert.ok(match, `gradle.properties must declare a concrete ${key}`);
    return match[1];
  };
  return { modeljars: read("modeljarsVersion"), models: read("modelsVersion"), vectors: read("vectorsVersion") };
}

test("every Gradle lockfile pins the configured Models and Vectors versions", async () => {
  const expected = await authoritativeVersions();
  const stale = [];
  let checked = 0;
  for (const item of await readdir(repositoryRoot, { withFileTypes: true })) {
    if (!item.isDirectory() || SKIP_DIRECTORIES.has(item.name)) continue;
    const relative = path.join(item.name, "gradle.lockfile");
    let contents;
    try {
      contents = await readFile(path.join(repositoryRoot, relative), "utf8");
    } catch (error) {
      if (error.code === "ENOENT") continue;
      throw error;
    }
    checked++;
    for (const line of contents.split(/\r?\n/)) {
      const match = line.match(/^com\.integrallis:((?:models|backend|vectors)(?:-[^:]+)?):([^=]+)=(.+)$/);
      if (!match) continue;
      const [, artifact, version, configurations] = match;
      const family = artifact === "vectors" || artifact.startsWith("vectors-") ? "vectors" : "models";
      if (version !== expected[family]) {
        stale.push(`${relative}: com.integrallis:${artifact}:${version} (${configurations}; expected ${expected[family]})`);
      }
    }
  }
  assert.ok(checked > 0, "Expected module Gradle lockfiles to audit");
  assert.deepEqual(stale.sort(), [], `Stale dependency locks:\n  ${stale.sort().join("\n  ")}`);
});

const SKIP_DIRECTORIES = new Set([
  "build", "node_modules", ".git", ".gradle", "benchmark-results", "catalog",
]);
const TEXT = new Set([".md", ".html", ".js", ".yml", ".yaml", ".adoc", ".json", ".txt"]);
// Owned by verify-site-version.mjs instead, which compares them against Maven Central's <release>.
//
// These two were checked by both gates under different authorities and could not satisfy either
// without breaking the other: this gate reads gradle.properties, which is the version the tree
// BUILDS and which the catalog's composition pins follow, while the site must advertise a version a
// visitor can actually resolve. Central is the right authority for a copy-paste snippet and the
// build property is the right authority for everything else, so each gate now owns its own files.
const SITE_OWNED = new Set(["site/index.html", "site/assets/dependency-snippets.js"]);

// Evidence records under experiments/<name>/results are pinned to the runtime they were produced
// on (the LLaVA central-runtime receipt names every 0.5.19 jar it verified by SHA-256). Rewriting
// them when the build pin moves would falsify the record; the gates that own them compare each
// catalog entry's backendVersion with its own release verification (vision-evidence-gate.mjs,
// component-evidence-gate.mjs), not with gradle.properties. Documents a reader copies from stay in.
const EVIDENCE_RESULTS = /^experiments\/[^/]+\/results$/;

async function* documents(dir) {
  for (const item of await readdir(dir, { withFileTypes: true })) {
    if (item.isDirectory()) {
      if (SKIP_DIRECTORIES.has(item.name)) continue;
      if (EVIDENCE_RESULTS.test(path.relative(repositoryRoot, path.join(dir, item.name)))) continue;
      yield* documents(path.join(dir, item.name));
    } else if (TEXT.has(path.extname(item.name)) && !/CHANGELOG/i.test(item.name)) {
      yield path.join(dir, item.name);
    }
  }
}

test("every document cites the current version of each library", async () => {
  // AUDITED 2026-10-23. docs/github-setup.md documented the release graph as modeljars 0.1.57 ->
  // models 0.3.58 -> vectors-core 0.1.29 against a published 0.1.64 -> 0.5.4 -> 0.1.30, and
  // site/apple/index.html told a reader to depend on backend-apple 0.3.42. Nothing checked either,
  // so both drifted for releases at a time while naming coordinates a reader would copy.
  const expected = await authoritativeVersions();
  const coordinate =
    /(org\.modeljars|com\.integrallis):([A-Za-z0-9.-]+):(\d+\.\d+\.\d+)/g;
  const stale = [];

  for await (const file of documents(repositoryRoot)) {
    const relative = path.relative(repositoryRoot, file);
    if (SITE_OWNED.has(relative)) continue;
    const text = await readFile(file, "utf8");
    for (const match of text.matchAll(coordinate)) {
      const [, group, artifact, cited] = match;
      const family =
        group === "org.modeljars"
          ? "modeljars"
          : artifact.startsWith("vectors")
            ? "vectors"
            : "models";
      if (cited !== expected[family]) {
        stale.push(`${relative}: ${group}:${artifact}:${cited} (current ${expected[family]})`);
      }
    }
  }

  assert.deepEqual(
    [...new Set(stale)].sort(),
    [],
    `Documents cite versions that are not current:\n  ${[...new Set(stale)].sort().join("\n  ")}`,
  );
});
