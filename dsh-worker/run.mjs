/**
 * M11 isolated DSH production AgentLoop exercise. No default application profile,
 * shell, filesystem tools, provider plugin, remote model, telemetry or persistence.
 * The published testkit mounts actual core prerequisites; it is not a production launcher.
 */
import { createRequire } from 'node:module';
import { Context } from '@deepseek-ai/cordis';
import { createUserMessage, LlmAdapter } from '@deepseek-ai/dsh-llm';
import { defineTool } from '@deepseek-ai/dsh-tools';
import { mountAgentLoopTestDependencies, mountAgentLoopTestHarness } from '@deepseek-ai/dsh-agent-loop-testkit';

const VERSION = '0.4.0-rc.1';
const require = createRequire(import.meta.url);
for (const pkg of ['dsh-agent-loop','dsh-agent-loop-testkit','dsh-tools','dsh-llm']) {
  if (require('@deepseek-ai/'+pkg+'/package.json').version !== VERSION) throw new Error('Unpinned DSH package: '+pkg);
}
const TOOL = 'fixture_graph';
const CALL_ID = 'fixture-call-1';
const assert = (condition, reason) => { if (!condition) throw new Error(reason); };
const id = x => typeof x === 'string' && /^[A-Za-z0-9._:-]{1,128}$/.test(x);
const seed = x => typeof x === 'string' && /^artifact:\/\/[A-Za-z0-9_-]{1,80}@v[1-9][0-9]{0,8}$/.test(x);
const text = x => typeof x === 'string' && x.length <= 512;
const readBounded = async () => {
  let size = 0; const chunks = [];
  for await (const chunk of process.stdin) {
    size += chunk.length; assert(size <= 16_384, 'fixture input too large'); chunks.push(chunk);
  }
  return JSON.parse(Buffer.concat(chunks).toString('utf8'));
};
function validate(x) {
  assert(x && x.protocolVersion === 1 && id(x.controlTaskId) && id(x.attemptId) &&
    Number.isSafeInteger(x.leaseEpoch) && x.leaseEpoch > 0 && id(x.sessionId) && id(x.workspaceId) &&
    seed(x.inputArtifactRef) && x.capabilityVersion === '1.0.0' && x.graphWork &&
    id(x.graphWork.graphId) && id(x.graphWork.nodeId) && Array.isArray(x.graphWork.inputs), 'invalid immutable fixture envelope');
  assert(x.graphWork.inputs.length <= 2, 'too many inputs');
  for (const item of x.graphWork.inputs) {
    assert(item && id(item.name) && id(item.artifactId) && Number.isSafeInteger(item.version) && item.version > 0 &&
      text(item.contents), 'invalid artifact input');
  }
  const names = x.graphWork.inputs.map(i => i.name).join(',');
  const contract = { 'cap.prepare': '', 'cap.analyze-local': 'prepared', 'cap.combine': 'analysis,validation' };
  assert(Object.hasOwn(contract, x.capabilityId) && contract[x.capabilityId] === names, 'unsupported node or input contract');
  // Deep copy then freeze the specific typed data rather than permitting any model-selected input.
  return Object.freeze({ ...x, graphWork: Object.freeze({ ...x.graphWork,
    inputs: Object.freeze(x.graphWork.inputs.map(i => Object.freeze({...i}))) }) });
}
function compute(x) {
  switch (x.capabilityId) {
    case 'cap.prepare': return 'prepared:' + x.inputArtifactRef;
    case 'cap.analyze-local': return 'analyzed:' + x.graphWork.inputs[0].contents;
    case 'cap.combine': return 'combined:' + x.graphWork.inputs[0].contents + '|' + x.graphWork.inputs[1].contents;
    default: throw new Error('unsupported fixture capability');
  }
}
class OfflineModel extends LlmAdapter {
  calls = 0;
  observed = undefined;
  sessionId;
  constructor(sessionId) { super(); this.sessionId = sessionId; }
  async resolveModel(provider, model) { return { provider, id: model, name: model, defaultMaxTokens: 512 }; }
  async *stream(options) {
    assert(options.sessionId === this.sessionId, 'model routed to wrong session');
    assert(Array.isArray(options.tools) && options.tools.length === 1 && options.tools[0].name === TOOL, 'unexpected model-visible tool');
    this.calls++;
    if (this.calls === 1) {
      yield { type:'block-start', index:0, blockType:'tool-call' };
      yield { type:'block-end', index:0, block:{type:'tool-call',id:CALL_ID,name:TOOL,arguments:'{}'} };
      yield { type:'usage', usage:{inputTokens:0,outputTokens:0} };
      yield { type:'finish', reason:{kind:'tool-calls'} };
      return;
    }
    assert(this.calls === 2, 'unexpected model round');
    const results = options.messages.filter(m => m.role === 'tool' && m.toolCallId === CALL_ID);
    assert(results.length === 1 && !results[0].isError && results[0].content.length === 1 &&
      results[0].content[0].type === 'text' && text(results[0].content[0].text), 'tool result not observed by scripted model');
    this.observed = results[0].content[0].text;
    yield {type:'block-start',index:0,blockType:'text'};
    yield {type:'text-delta',index:0,text:this.observed};
    yield {type:'block-end',index:0,block:{type:'text',text:this.observed}};
    yield {type:'usage',usage:{inputTokens:0,outputTokens:0}};
    yield {type:'finish',reason:{kind:'stop'}};
  }
}
async function run(input) {
  const x = validate(input);
  const ctx = new Context();
  let toolCalls = 0;
  const adapter = new OfflineModel(x.sessionId);
  try {
    // The workingDirectory option stays false, the registry is native (not PTC), and
    // only this immutable read-only fixture tool is registered.
    await mountAgentLoopTestDependencies(ctx, {systemPrompt:{personaPrefix:''},tools:{mode:'native'}});
    ctx.llm.registerAdapter(['fixture-offline'], adapter);
    ctx.tools.register(defineTool({
      name:TOOL, description:'Compute the fixed read-only synthetic graph node from immutable bound inputs.',
      parameters:{}, output:{schema:{type:'string'},render(_args,value){return [{type:'text',text:value}];}},
      async execute(args) {
        assert(Object.keys(args).length === 0 && ++toolCalls === 1, 'unexpected tool arguments or repeat');
        const result = compute(x); assert(text(result), 'fixture result too large'); return result;
      }
    }));
    const harness = await mountAgentLoopTestHarness(ctx);
    const agent = await harness.create(x.sessionId,{provider:'fixture-offline',model:'scripted-no-network'});
    const idle = new Promise((resolve, reject) => {
      const limit = setTimeout(()=>{unsubscribe();reject(new Error('DSH turn timed out'));},8_000);
      const unsubscribe = ctx.on('agent/status',({agent:subject,status})=>{
        if(subject === agent && status === 'idle'){clearTimeout(limit);unsubscribe();resolve();}
      });
    });
    agent.followup(createUserMessage({content:[{type:'text',text:'Run the authorized fixture graph node.'}],source:{kind:'user'}}));
    await idle; await agent.whenIdle();
    const events=agent.session.snapshotEvents();
    const calls=events.filter(e=>e.type==='tool/call');
    const results=events.filter(e=>e.type==='tool/result');
    const final=events.filter(e=>e.type==='assistant/message').at(-1)?.data.message;
    const turnEnd=events.filter(e=>e.type==='turn/end').at(-1);
    assert(adapter.calls===2&&toolCalls===1&&calls.length===1&&calls[0].data.name===TOOL&&
      results.length===1&&!results[0].data.error&&!results[0].data.message.isError&&
      final?.content?.length===1&&final.content[0].type==='text'&&final.content[0].text===adapter.observed&&
      turnEnd?.data.reason.kind==='completed', 'production loop evidence invalid');
    return {protocolVersion:1,runtimeVersion:VERSION,controlTaskId:x.controlTaskId,attemptId:x.attemptId,
      leaseEpoch:x.leaseEpoch,sessionId:x.sessionId,workspaceId:x.workspaceId,result:final.content[0].text,
      modelCalls:adapter.calls,toolCalls,sessionToolCalls:calls.length,sessionToolResults:results.length,
      sessionEventCount:events.length,turnEndReason:turnEnd.data.reason.kind};
  } finally { await ctx.fiber.dispose(); }
}
try {
  const result=await run(await readBounded());
  process.stdout.write(JSON.stringify(result)+'\n');
} catch(error) {
  console.error('DSH fixture error:',error instanceof Error?error.message:'unknown error');
  process.exitCode=1;
}
