// Runs the REAL injected reload script in a stub browser and reports what it did.
// Usage: node reload_script_harness.mjs <script-file> <scenario-json>
// scenario: {"answers":[{"status":404,"body":"..."} | {"reject":"msg"}], "checks": n}
// Prints JSON: {"reloads": n, "consoleLines": n, "lines": [...]}
import fs from 'node:fs';
import vm from 'node:vm';

const [scriptPath, scenarioJson] = process.argv.slice(2);
const scenario = JSON.parse(scenarioJson);
let reloads = 0;
const lines = [];
let call = 0;
const record = (...args) => lines.push(args.map(String).join(' '));
const ctx = {
  console: { log: () => {}, warn: record, error: record, info: () => {} },
  window: {
    location: { reload: () => { reloads += 1; } },
    dispatchEvent: () => true,
  },
  CustomEvent: class { constructor(type, init) { this.type = type; this.detail = init && init.detail; this.defaultPrevented = false; } },
  setInterval: () => 1,
  clearInterval: () => {},
  setTimeout,
  Promise, Number, String, Set, Error,
  fetch: async () => {
    const a = scenario.answers[Math.min(call, scenario.answers.length - 1)];
    call += 1;
    if (a.reject) throw new TypeError(a.reject);
    return { ok: a.status >= 200 && a.status < 300, status: a.status, text: async () => a.body };
  },
};
vm.createContext(ctx);
vm.runInContext(fs.readFileSync(scriptPath, 'utf8'), ctx);
// The script's own start-up check already ran once; drain it, then run the rest.
await new Promise(r => setTimeout(r, 0));
for (let i = 1; i < scenario.checks; i++) {
  await ctx.brCheckReload();
}
await new Promise(r => setTimeout(r, 0));
process.stdout.write(JSON.stringify({ reloads, consoleLines: lines.length, lines }));
