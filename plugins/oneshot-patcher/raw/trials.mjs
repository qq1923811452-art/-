// Three disposable toy projects. No caller-provided paths, commands or code.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {packContext} from '../server/lib/packer.mjs';
import {lineHash2} from '../server/lib/hashline.mjs';
import {sha256Buffer as sha} from '../server/lib/paths.mjs';
import {prepareRepair,mergeRepair} from './repair.mjs';
import {runnerSkipReason} from './replica-runner.mjs';

const cases = [
  {name:'minutes', first:'n *', fixed:'n * 60', sample:3, expected:180, action:'REPAIR_SYNTAX'},
  {name:'tickets', first:'Math.floor(n / 4)', fixed:'Math.ceil(n / 4)', sample:9, expected:3,
    action:'REPAIR_TEST', hint:'Each ticket covers up to four people. Nine people need three tickets.'},
  {name:'score', first:'n + 1', action:'REPACK'},
];

async function trial({name,first,fixed,sample,expected,action,hint}) {
  if (runnerSkipReason && action === 'REPAIR_TEST') {
    console.log(`${name}: SKIP (${runnerSkipReason})`);
    return;
  }
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'oneshot-toy-')));
  try {
    const workspace = path.join(root,'app'), data = path.join(root,'private');
    fs.mkdirSync(workspace);
    const target = `${name}.mjs`, file = path.join(workspace,target);
    const code = expr => `export const ${name} = n => ${expr};`;
    const baseline = `${code('n')}\n// local note\n`;
    fs.writeFileSync(file,baseline);
    const tests = [];
    if (fixed) {
      const source = `import test from 'node:test';
import assert from 'node:assert/strict';
import {${name}} from './${target}';
test('example',()=>assert.equal(${name}(${sample}),${expected}));
`;
      fs.writeFileSync(path.join(workspace,'toy.test.mjs'),source);
      tests.push({path:'toy.test.mjs',sha256:sha(source),public_hint:hint});
    }
    const pack = await packContext({mode:'pack',workspace_root:workspace,plugin_data_dir:data,
      format:'selective_hashline',targets:[target],slices:{[target]:[[1,1]]},auto_deps:false,skip_repo_map:true});
    const source = {workspace,data,id:pack.bundle_id,pin:pack.bundle_xml_sha256};
    const plan = {source,tests};
    const reply = expr => Buffer.from(`@@BEGIN ${source.id}\n@@FILE ${target}\n@@REPLACE 1:${lineHash2(code('n'))}\n${code(expr)}\n@@END\n@@DONE\n`);
    if (action === 'REPACK') fs.appendFileSync(file,'// saved in editor\n');
    const initial = fs.readFileSync(file);
    const out = await prepareRepair(plan,reply(first),action === 'REPAIR_TEST' ? sha(reply(first)) : undefined);
    assert.equal(out.action,action);
    if (action === 'REPACK') {
      assert.equal(out.ticket_id,undefined);
      console.log(`${name}: ${out.receipt.status} -> REPACK (no XML)`);
    } else {
      const correction = Buffer.from(`@@REPAIR ${out.ticket_id}\n@@FIX 0:0\n${code(fixed)}\n@@END\n@@DONE\n`);
      const merged = await mergeRepair(plan,reply(first),out.ticket_id,correction);
      assert.equal(merged.action,'REVIEW');
      const actual = fs.readFileSync(path.join(data,`proposal-${merged.reply_sha256}.txt`));
      // Only the reviewed in-script example is approved, never arbitrary output.
      assert.deepEqual(actual,reply(fixed));
      if (runnerSkipReason) {
        console.log(`${name}: SKIP runner (${runnerSkipReason}); ${action} -> STAGED_ONLY`);
      } else {
        const result = await prepareRepair(plan,actual,sha(reply(fixed)));
        assert.equal(result.action,'DONE');
        console.log(`${name}: ${action} (${out.estimated_tokens} estimated tokens) -> STAGED_ONLY -> PASS`);
      }
    }
    assert.deepEqual(fs.readFileSync(file),initial);
    assert.equal(sha(fs.readFileSync(pack.bundle_path)),source.pin);
    assert.equal(fs.existsSync(path.join(data,'snapshots')),false);
  } finally { fs.rmSync(root,{recursive:true,force:true}); }
}

const select = process.argv.slice(2);
const jobs = select.length === 0 ? cases : cases.filter(c => c.name === select[0]);
assert.ok(select.length <= 1 && jobs.length,'Usage: node trials.mjs [minutes|tickets|score]');
for (const job of jobs) await trial(job);
