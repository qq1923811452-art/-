import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {createRequire} from 'node:module';
import {pathToFileURL} from 'node:url';
import {hostConfig,editorConfig} from './host-config.mjs';
import {bind} from './bind.mjs';
import {isMainModule,sha256Buffer as sha} from '../server/lib/paths.mjs';
import {lineHash2} from '../server/lib/hashline.mjs';
import {privatePath} from './strict.mjs';

export async function probeDsh(root,plan,reply,clientDir,targets,expectedVersion) {
  const file = path.join(root,'plan.json');
  fs.writeFileSync(file,JSON.stringify(plan),{mode:0o600,flag:'wx'});
  const [snippet] = await hostConfig('dsh',file,'--share-context');
  const manifest = path.join(fs.realpathSync(clientDir),'package.json');
  const pkg = JSON.parse(fs.readFileSync(manifest,'utf8'));
  assert.equal(pkg.name,'@deepseek-ai/dsh-mcp-client');
  if (expectedVersion) assert.equal(pkg.version,expectedVersion);
  const local = createRequire(manifest);
  const load = name=>import(pathToFileURL(local.resolve('@deepseek-ai/'+name)).href);
  const {Context} = await load('cordis');
  const {SystemPrompt} = await load('dsh-system-prompt');
  const {ToolsService} = await load('dsh-tools');
  const {McpClientHost} = await load('dsh-mcp-client');
  const ctx = new Context();
  new SystemPrompt(ctx,{});
  new ToolsService(ctx);
  const host = new McpClientHost(ctx);
  const config = host.validate(snippet.config,[snippet.config.serverName]);
  const probe = await host.probe(config,{timeoutMs:30000});
  assert.ok(probe.ok && probe.closeConfirmed && !probe.cleanupError && !probe.truncated,probe.stage);
  assert.deepEqual(probe.toolNames.sort(),['read_context','verify_reply']);
  const instance = host.mount(config);
  const tool = name=>ctx.tools.get(`mcp__${config.serverName}__${name}`);
  try {
    assert.equal((await instance.ready).current().state,'connected');
    const run = async (name,args)=>{
      const out = await tool(name).execute(args,{signal:AbortSignal.timeout(30000)});
      return out.structuredContent ?? JSON.parse(out.content[0].text);
    };
    const context = await run('read_context',{});
    assert.equal(context.bundle_id,plan.source.id);
    assert.deepEqual(context.targets.map(t=>t.path).sort(),[...targets].sort());
    const receipt = await run('verify_reply',{reply:reply.toString()});
    assert.deepEqual(receipt,{stage:'APPLY',status:'STAGED_ONLY',changed:targets.length,reply_sha256:sha(reply)});
    assert.ok(!tool('apply_patch_batch'));
    console.log(`PASS DSH MCP client ${pkg.version} in-memory probe + mount; shared visible segments; ${targets.length}-file STAGED_ONLY`);
  } finally {
    const res = await instance.dispose();
    assert.ok(res.closeConfirmed && !res.cleanupError && !tool('verify_reply'));
  }
  const [editor] = editorConfig('dsh',plan.source.workspace,plan.source.data);
  const cfg = host.validate(editor.config,[editor.config.serverName]);
  const probed = await host.probe(cfg,{timeoutMs:30000});
  assert.ok(probed.ok && probed.closeConfirmed && !probed.cleanupError && !probed.truncated,probed.stage);
  assert.deepEqual(probed.toolNames.sort(),['apply_patch_batch','pack_context','rollback_patch']);
  const mounted = host.mount(cfg);
  try {
    assert.equal((await mounted.ready).current().state,'connected');
    const resume = extra=>ctx.tools.get(`mcp__${cfg.serverName}__pack_context`).execute(
      {mode:'resume',bundle_id:plan.source.id,...extra},{signal:AbortSignal.timeout(30000)});
    const r = await resume({});
    assert.equal((r.structuredContent ?? JSON.parse(r.content[0].text)).integrity_status,'verified');
    for (const extra of [{typo:true},{workspace_root:plan.source.data}]) {
      const denied = await resume(extra).then(v=>Boolean(v.isError),()=>true);
      assert.ok(denied);
    }
    console.log(`PASS DSH MCP client ${pkg.version} editor probe + mount; three tools, resume, unknown key & foreign workspace denied`);
  } finally {
    const res = await mounted.dispose();
    assert.ok(res.closeConfirmed && !res.cleanupError);
  }
}

// Optional installed DSH client, in memory only. No profile discovery or changes.
if (isMainModule(import.meta.url)) {
  let root;
  try {
    const [dir,...extra]=process.argv.slice(2);
    if (!path.isAbsolute(dir) || extra.length || !privatePath(fs.realpathSync(os.tmpdir()))) throw new Error();
    root=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'oneshot-probe-')));
    const app=path.join(root,'app'), before='export const value=1;', name='value.mjs';
    fs.mkdirSync(app);
    fs.writeFileSync(path.join(app,name),before+'\n');
    const binding=await bind(app,root,name);
    const plan=JSON.parse(fs.readFileSync(binding.plan));
    const reply=Buffer.from(`@@BEGIN ${binding.bundle_id}\n@@FILE ${name}\n@@REPLACE 1:${lineHash2(before)}\nexport const value=2;\n@@END\n@@DONE\n`);
    await probeDsh(root,plan,reply,dir,[name]);
    assert.equal(fs.readFileSync(path.join(app,name),'utf8'),before+'\n');
    console.log('PASS disposable source unchanged; no profile loaded');
  } catch (err) {
    console.error('DSH probe failed. Use an absolute installed client package directory and a private temp directory.',err.code ?? '');
    process.exitCode=1;
  } finally {
    if(root) fs.rmSync(root,{recursive:true,force:true});
  }
}
