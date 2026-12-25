// Generate a snippet for review, never read or write any host profile.
import path from 'node:path';
import fs from 'node:fs';
import os from 'node:os';
import {fileURLToPath} from 'node:url';
import {disjointRoots,isMainModule} from '../server/lib/paths.mjs';
import {loadBinding,privatePath} from './strict.mjs';

const entry = fileURLToPath(new URL('./strict.mjs',import.meta.url));

export async function hostConfig(host,file,...flags) {
  if (flags.length && (flags.length !== 1 || flags[0] !== '--share-context')) throw new Error('Bad option');
  const {digest,tmp} = await loadBinding(file);
  return preview(host,'oneshot_strict',entry,[file,digest,...flags],tmp,{});
}

export function editorConfig(host,workspace,data,...flags) {
  if (flags.length && (flags.length !== 1 || flags[0] !== '--ui')) throw new Error('Bad option');
  return fixedConfig(host,workspace,data,false,flags.length === 1);
}

export function scoutConfig(host,workspace,data,...flags) {
  if (flags.length) throw new Error('Scout has no UI or context-sharing flags');
  return fixedConfig(host,workspace,data,true,false);
}

function fixedConfig(host,workspace,data,scout,ui) {
  if (![workspace,data].every(p=>path.isAbsolute(p) && fs.statSync(p).isDirectory())) throw new Error('Expected directories');
  workspace = fs.realpathSync(workspace);
  data = fs.realpathSync(data);
  const tmp = fs.realpathSync(os.tmpdir());
  if (!privatePath(data) || !privatePath(tmp) || !fs.statSync(tmp).isDirectory() || !disjointRoots(workspace,data)) {
    throw new Error('Use a separate private data directory');
  }
  const script = scout ? '../server/scout.mjs' : '../server/index.mjs';
  return preview(host,scout ? 'oneshot_scout' : 'oneshot_editor',fileURLToPath(new URL(script,import.meta.url)),
    [],tmp,{PLUGIN_DATA_DIR:data,ONESHOT_WORKSPACE_ROOT:workspace,
      ONESHOT_WORKSPACE_POLICY:'fixed',ONESHOT_UI_MODE:ui ? 'enabled' : 'disabled'});
}

function preview(host,name,entry,params,tmp,options) {
  const android = process.platform === 'android';
  const command = android ? '/system/bin/linker64' : process.execPath;
  const args = [...(android ? [process.execPath] : []),entry,...params];
  const env = android ? {TMPDIR:tmp,...options} : options;
  for (const value of [command,...args,...Object.values(env)]) {
    if (/[\p{Cc}\p{Cs}]|\$\{/u.test(value)) throw new Error('Unsafe config string');
  }
  const launch = {command,args,env};
  if (host === 'stdio') return launch;
  if (host === 'antigravity') return {mcpServers:{[name]:launch}};
  if (host === 'dsh') {
    // JSON flow syntax is valid YAML, including Windows paths and spaces.
    return [{id:`mcp-${name.replace('_','-')}`,name:'@deepseek-ai/dsh-mcp-client',config:{
      serverName:name,transport:'stdio',...launch,cwd:path.dirname(entry),
      failOnStartupError:true,startupTimeoutMs:30000,toolCallTimeoutMs:120000,
    }}];
  }
  if (host === 'codnexture') {
    const lines = [`[mcp_servers.${name}]`,`command = ${JSON.stringify(command)}`,
      `args = ${JSON.stringify(args)}`,'startup_timeout_sec = 30','tool_timeout_sec = 120'];
    if (Object.keys(env).length) lines.push(`env = { ${Object.entries(env).map(([k,v])=>`${k} = ${JSON.stringify(v)}`).join(', ')} }`);
    return lines.join('\n');
  }
  throw new Error('Unknown host');
}

if (isMainModule(import.meta.url)) {
  try {
    const [mode,...args] = process.argv.slice(2);
    const out = mode === '--scout' ? scoutConfig(...args) :
      mode === '--editor' ? editorConfig(...args) : await hostConfig(mode,...args);
    console.log(typeof out === 'string' ? out : JSON.stringify(out,null,2));
  } catch {
    console.error('Usage: node host-config.mjs stdio|antigravity|dsh|codnexture ABSOLUTE_PLAN [--share-context]');
    console.error('Writable editor: node host-config.mjs --editor HOST ABS_WORKSPACE ABS_PRIVATE_DATA [--ui]');
    console.error('Isolated scout: node host-config.mjs --scout HOST ABS_WORKSPACE ABS_PRIVATE_DATA');
    process.exitCode = 1;
  }
}
