#!/usr/bin/env node
// Builds catalog/catalog.json from catalog/sources.json plus live GitHub data.
//
//   node tools/build-catalog.js
//
// Without a token GitHub allows 60 requests an hour, and each project costs two
// (releases + repository info). When the limit runs out, the script keeps the
// values from the previous catalog.json, so running it again later fills the gaps.
// Set GITHUB_TOKEN (the scheduled workflow does) to lift the limit.
'use strict';
const fs = require('fs');
const path = require('path');
const { apkPackageName } = require('./apk-package.js');

const root = path.join(__dirname, '..');
const SOURCES = path.join(root, 'catalog', 'sources.json');
const OUTPUT = path.join(root, 'catalog', 'catalog.json');
const ASSET_COPY = path.join(root, 'android', 'app', 'src', 'main', 'assets', 'catalog.json');

// File types a game from each platform usually comes in, for the app's folder scan.
const PLATFORM_EXTENSIONS = {
  'N64': ['z64', 'n64', 'v64'],
  'SNES': ['sfc', 'smc'],
  'GBA': ['gba'],
  'Game Boy': ['gb', 'gbc'],
  'PlayStation': ['bin', 'cue', 'iso', 'img', 'chd', 'pbp'],
  'GameCube': ['iso', 'gcm', 'rvz', 'ciso'],
  'Wii': ['iso', 'wbfs', 'rvz'],
  'Xbox 360': ['iso', 'xex', 'zar'],
  'Switch': ['nsp', 'xci'],
  'PC': [],
};

let rateLimited = false;
let requests = 0;

async function github(apiPath) {
  if (rateLimited) return { skipped: true };
  const headers = { 'Accept': 'application/vnd.github+json', 'User-Agent': 'catalog-builder' };
  if (process.env.GITHUB_TOKEN) headers.Authorization = `Bearer ${process.env.GITHUB_TOKEN}`;
  requests++;
  let res;
  try {
    res = await fetch(`https://api.github.com${apiPath}`, { headers });
  } catch (err) {
    return { error: `network error: ${err.message}` };
  }
  if ((res.status === 403 || res.status === 429) && res.headers.get('x-ratelimit-remaining') === '0') {
    rateLimited = true;
    return { skipped: true };
  }
  if (res.status === 404) return { error: 'not found' };
  if (!res.ok) return { error: `HTTP ${res.status}` };
  return { data: await res.json() };
}

// Newest release that actually carries an APK; stable releases win over prereleases.
function pickRelease(releases) {
  const usable = releases.filter(r => !r.draft);
  const hasApk = r => r.assets.some(a => /\.apk$/i.test(a.name));
  const chosen = usable.find(r => !r.prerelease && hasApk(r)) || usable.find(hasApk) || usable[0];
  if (!chosen) return null;
  return {
    tag: chosen.tag_name,
    name: chosen.name || chosen.tag_name,
    publishedAt: chosen.published_at,
    prerelease: chosen.prerelease,
    url: chosen.html_url,
    assets: chosen.assets
      .filter(a => /\.apk$/i.test(a.name))
      .map(a => ({ name: a.name, url: a.browser_download_url, size: a.size })),
  };
}

async function main() {
  const sources = JSON.parse(fs.readFileSync(SOURCES, 'utf8'));
  const previous = fs.existsSync(OUTPUT) ? JSON.parse(fs.readFileSync(OUTPUT, 'utf8')) : { entries: [] };
  const old = Object.fromEntries(previous.entries.map(e => [e.id, e]));
  const seen = new Set();
  const entries = [];
  const problems = [];

  // Pass 1: releases for everything (the part users care about most).
  const releases = {};
  for (const p of sources.projects) {
    if (seen.has(p.id)) throw new Error(`duplicate id in sources.json: ${p.id}`);
    seen.add(p.id);
    const r = await github(`/repos/${p.repo}/releases?per_page=15`);
    if (r.error) problems.push(`${p.id}: releases ${r.error}`);
    releases[p.id] = r;
  }

  // Pass 2: repository description, stars, archived flag.
  for (const p of sources.projects) {
    const prev = old[p.id] || {};
    const rel = releases[p.id];
    const info = await github(`/repos/${p.repo}`);
    if (info.error) problems.push(`${p.id}: repository ${info.error}`);

    const release = rel.data ? pickRelease(rel.data) : (prev.release || null);
    if (rel.data && !release) problems.push(`${p.id}: no releases published`);
    else if (release && release.assets.length === 0) problems.push(`${p.id}: latest release has no APK`);

    // The package name comes from the APK itself; sources.json is only a fallback.
    // Re-read it only when the release's first APK changes.
    let packageName = p.packageName || null;
    let packageSource = null;
    const firstApk = release && release.assets[0];
    if (firstApk) {
      if (prev.packageSource === firstApk.url && prev.packageName) {
        packageName = prev.packageName;
        packageSource = prev.packageSource;
      } else {
        try {
          packageName = await apkPackageName(firstApk.url, firstApk.size);
          packageSource = firstApk.url;
        } catch (err) {
          problems.push(`${p.id}: could not read the package name from the APK (${err.message})`);
          if (prev.packageSource && prev.packageName) packageName = prev.packageName;
        }
      }
    }

    entries.push({
      id: p.id,
      name: p.name,
      platform: p.platform,
      kind: p.kind,
      repo: p.repo,
      homepage: `https://github.com/${p.repo}`,
      packageName,
      // The APK the package name was read from; null means it is an unverified hint.
      packageSource,
      // The project's own one-line description from GitHub.
      description: p.description || (info.data ? info.data.description : prev.description) || null,
      requires: p.requires || 'Your own copy of the original game. The project page explains which files it needs.',
      stars: info.data ? info.data.stargazers_count : (prev.stars ?? null),
      // When the project's repository was created: lets the app tell a new port from an update.
      createdAt: info.data ? info.data.created_at : (prev.createdAt ?? null),
      // How the app's folder scan recognises the user's own copy of the game.
      match: {
        extensions: p.extensions || PLATFORM_EXTENSIONS[p.platform] || [],
        keywords: p.keywords || [],
        files: (p.files || []).map(f => f.toLowerCase()),
        sha1: (p.sha1 || []).map(h => h.toLowerCase()),
      },
      archived: info.data ? info.data.archived : (prev.archived ?? false),
      missing: Boolean(info.error === 'not found' || rel.error === 'not found'),
      release,
    });
  }

  entries.sort((a, b) => a.name.localeCompare(b.name));
  const catalog = { version: 1, generated: new Date().toISOString(), credits: sources.credits || null, entries };
  const json = JSON.stringify(catalog, null, 1) + '\n';
  fs.writeFileSync(OUTPUT, json);
  if (fs.existsSync(path.dirname(path.dirname(ASSET_COPY)))) {
    fs.mkdirSync(path.dirname(ASSET_COPY), { recursive: true });
    fs.writeFileSync(ASSET_COPY, json);   // bundled copy, used when the phone is offline
  }

  const withApk = entries.filter(e => e.release && e.release.assets.length).length;
  console.log(`${entries.length} projects, ${withApk} with a downloadable APK, ${requests} GitHub requests.`);
  if (rateLimited) console.log('GitHub rate limit reached: some projects kept their previous data. Run again in an hour, or set GITHUB_TOKEN.');
  if (problems.length) console.log('Needs a look:\n  ' + problems.join('\n  '));
}

main().catch(err => { console.error(err); process.exit(1); });
