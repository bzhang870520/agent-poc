import test from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync,rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const runner=fileURLToPath(new URL('./run.mjs',import.meta.url));
const base={protocolVersion:1,controlTaskId:'task-1',attemptId:'attempt-1',leaseEpoch:1,sessionId:'session-1',
  workspaceId:'workspace-1',capabilityVersion:'1.0.0',inputArtifactRef:'artifact://sample@v1'};
const input=(capabilityId,inputs=[])=>({...base,capabilityId,graphWork:{graphId:'graph-1',nodeId:'node-1',inputs}});
const artifact=(name,contents)=>({name,artifactId:'fixture-'+name,version:1,contents});
function invoke(body){
  const dir=mkdtempSync(join(tmpdir(),'dsh-worker-test-'));
  try{return spawnSync(process.execPath,[runner],{cwd:dir,env:{HOME:dir,DSH_HOME:dir,TMPDIR:dir},
    input:JSON.stringify(body),encoding:'utf8',timeout:15_000,maxBuffer:16_384});}
  finally{rmSync(dir,{recursive:true,force:true});}
}
function verify(body,expected){
  const proc=invoke(body);assert.equal(proc.status,0,proc.stderr);
  const e=JSON.parse(proc.stdout);assert.equal(e.result,expected);
  assert.equal(e.runtimeVersion,'0.4.0-rc.1');assert.equal(e.sessionId,body.sessionId);
  assert.equal(e.controlTaskId,body.controlTaskId);assert.equal(e.workspaceId,body.workspaceId);
  assert.equal(e.modelCalls,2);assert.equal(e.toolCalls,1);assert.equal(e.sessionToolCalls,1);assert.equal(e.sessionToolResults,1);
  assert.ok(e.sessionEventCount>0);assert.equal(e.turnEndReason,'completed');
}
test('actual DSH loop prepare',()=>verify(input('cap.prepare'),'prepared:artifact://sample@v1'));
test('actual DSH loop local analyze',()=>verify(input('cap.analyze-local',[artifact('prepared','prepared:artifact://sample@v1')]),'analyzed:prepared:artifact://sample@v1'));
test('actual DSH loop combine',()=>verify(input('cap.combine',[artifact('analysis','analyzed:prepared:artifact://sample@v1'),artifact('validation','checked:prepared:artifact://sample@v1')]),'combined:analyzed:prepared:artifact://sample@v1|checked:prepared:artifact://sample@v1'));
test('fail closed remote capability and invalid graph inputs',()=>{
  for(const body of [input('cap.analyze'),input('cap.combine',[artifact('validation','bad')]),{...input('cap.prepare'),sessionId:'../outside'}]){
    const proc=invoke(body);assert.notEqual(proc.status,0);assert.equal(proc.stdout,'');
  }
});
