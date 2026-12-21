// Separate entry point: never register the editor, rollback or UI tools here.
import fs from 'node:fs';
import path from 'node:path';
import {createRequire} from 'node:module';
import {isMainModule,sha256Buffer} from '../server/lib/paths.mjs';
import {localPlan,checkedRetryGrants,readFile,verifyReplica} from './verify.mjs';

const sdk = createRequire(new URL('../package.json',import.meta.url));
const {Server} = sdk('@modelcontextprotocol/sdk/server/index.js');
const {StdioServerTransport} = sdk('@modelcontextprotocol/sdk/server/stdio.js');
const {ListToolsRequestSchema,CallToolRequestSchema} = sdk('@modelcontextprotocol/sdk/types.js');
const check = ok => { if (!ok) throw new Error('Invalid strict configuration'); };
const shareFlag = '--share-context';
export const privatePath = dir => !/^\/(?:sdcard|storage\/(?:emulated|self)|mnt\/(?:sdcard|runtime|user))(?:\/|$)/.test(dir);
const identity = dir => {
  const st = fs.lstatSync(dir);
  check(st.isDirectory() && fs.realpathSync(dir) === dir);
  return `${st.dev}:${st.ino}`;
};

export async function loadBinding(file,pin) {
  check(typeof file === 'string' && path.isAbsolute(file));
  const bytes = readFile(file,128 * 1024);
  const digest = sha256Buffer(bytes);
  check(pin === undefined || pin === digest);
  const input = JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(bytes));
  const {source,tmp} = localPlan(input);
  const canonical = fs.realpathSync(file);
  const rel = path.relative(source.workspace,canonical);
  check(path.isAbsolute(rel) || rel === '..' || rel.startsWith('..'+path.sep));
  check([canonical,source.data,tmp].every(privatePath));
  // The MCP transport has no test approval channel or support-file access.
  const plan = {source,tests:[],support:[]};
  const dirs = [source.workspace,source.data,tmp];
  const ids = dirs.map(identity);
  const recheck = () => {
    check(dirs.every((dir,i)=>identity(dir) === ids[i]));
    check(fs.realpathSync(file) === canonical && sha256Buffer(readFile(file,128*1024)) === digest);
  };
  await checkedRetryGrants(plan);
  recheck();
  return {plan,digest,recheck,tmp};
}

function visibleContext(id,grants) {
  const targets = [];
  for (const [rel,grant] of grants) {
    const segments = [];
    for (const [n,{key,last,text}] of grant.anchors) {
      if (segments.at(-1)?.end !== last) segments.push({start:n,end:last,lines:[]});
      segments.at(-1).lines.push(`${key}|${text}`);
    }
    targets.push({path:rel,segments});
  }
  const payload = {bundle_id:id,targets};
  check(Buffer.byteLength(JSON.stringify(payload)) <= 512 * 1024);
  return payload;
}

function result(value,error=false) {
  return {isError:error,structuredContent:value,content:[{type:'text',text:JSON.stringify(value)}]};
}

export async function strictServer(file,pin,...flags) {
  check(typeof pin === 'string' && (!flags.length || (flags.length === 1 && flags[0] === shareFlag)));
  const {plan,recheck} = await loadBinding(file,pin);
  const share = flags.includes(shareFlag);
  const server = new Server({name:'oneshot-strict',version:'1.0.0'},{capabilities:{tools:{}}});
  const tools = [{
    name:'verify_reply',
    description:'Stage a raw @@BEGIN ... @@DONE reply against the pinned bundle. @@BLOCK line:hh replaces one fully visible function. No source commit or tests.',
    inputSchema:{type:'object',properties:{reply:{type:'string',maxLength:2097152}},
      required:['reply'],additionalProperties:false},
  }];
  if (share) tools.push({
    name:'read_context',
    description:'Read only the locally shared editable Hashline segments. Never span separate segments.',
    inputSchema:{type:'object',properties:{},additionalProperties:false},
  });
  server.setRequestHandler(ListToolsRequestSchema,()=>({tools}));
  let busy = false;
  server.setRequestHandler(CallToolRequestSchema,async ({params})=>{
    if (busy) return result({status:'BUSY'},true);
    busy = true;
    try {
      const args = params.arguments ?? {};
      recheck();
      if (share && params.name === 'read_context' && !Object.keys(args).length) {
        const view = visibleContext(plan.source.id,await checkedRetryGrants(plan));
        recheck();
        return result(view);
      }
      check(params.name === 'verify_reply' && Object.keys(args).length === 1 &&
        Object.hasOwn(args,'reply') && typeof args.reply === 'string' && args.reply.isWellFormed() &&
        Buffer.byteLength(args.reply) <= 2097152);
      const reply = Buffer.from(args.reply);
      const receipt = await verifyReplica(plan,reply);
      recheck();
      return result({...receipt,reply_sha256:sha256Buffer(reply)},receipt.status !== 'STAGED_ONLY');
    } catch {
      return result({status:'REJECTED'},true);
    } finally { busy = false; }
  });
  return server;
}

if (isMainModule(import.meta.url)) {
  try {
    const server = await strictServer(...process.argv.slice(2));
    await server.connect(new StdioServerTransport());
  } catch {
    console.error('Strict MCP startup rejected; check the private plan, pin and bundle.');
    process.exitCode = 1;
  }
}
