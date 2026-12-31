// npm-install-table.mjs DIR -- joins the cell.json files of the npm install cells into one table.
import fs from 'node:fs';
import path from 'node:path';

const rows = fs.readdirSync(process.argv[2], { recursive: true }).filter((f) => f.endsWith('cell.json'))
  .map((f) => JSON.parse(fs.readFileSync(path.join(process.argv[2], f), 'utf8')))
  .sort((a, b) => `${a.os} ${a.npm} ${a.mode}`.localeCompare(`${b.os} ${b.npm} ${b.mode}`));
const main = (r) => r.steps.filter((s) => s.name.startsWith('wkappbot-code ') || s.name === 'npm install' || s.name.includes('claude --version'))
  .map((s) => `${s.name.replace('wkappbot-code ', '')} ${s.seconds}s/${s.mb}MB`).join(', ');
const table = ['| os | npm | mode | seconds | MB | steps | verdict |', '|---|---|---|---|---|---|---|',
  ...rows.map((r) => `| ${r.os} | ${r.npm} | ${r.mode} | ${r.seconds} | ${r.mb} | ${main(r)} | ${r.verdict}${r.why.length ? ': ' + r.why.join('; ') : ''} |`),
].join('\n');
console.log(table);
console.log(`cells ${rows.length}, red ${rows.filter((r) => r.verdict === 'RED').length}`);
if (process.env.GITHUB_STEP_SUMMARY) fs.appendFileSync(process.env.GITHUB_STEP_SUMMARY, table + '\n');
