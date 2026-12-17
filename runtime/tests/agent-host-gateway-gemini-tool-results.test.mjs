// A Gemini client may carry function responses on a `model` turn (Antigravity does); every
// protocol downstream must still get them as the caller's side of the calls.
//   node --test runtime/tests/agent-host-gateway-gemini-tool-results.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { translateRequest } from '../agent-host/lib/agents/gateway-translate.js';

const call = { id: 'call_probe_1', name: 'run_command', args: { CommandLine: 'echo hi' } };
const response = { output: 'Command exited with code 0.\n\nCommand output:\nhi\r\n' };

function body(responseRole) {
  return {
    systemInstruction: { parts: [{ text: 'sys' }] },
    contents: [
      { role: 'user', parts: [{ text: 'run it' }] },
      { role: 'model', parts: [{ functionCall: call }] },
      { role: responseRole, parts: [{ functionResponse: { id: call.id, name: call.name, response } }] },
    ],
    tools: [{ functionDeclarations: [{ name: 'run_command', description: 'run', parameters: { type: 'object', properties: { CommandLine: { type: 'string' } } } }] }],
  };
}

for (const role of ['model', 'user']) {
  test(`function responses on a ${role} turn reach OpenAI as tool messages`, () => {
    const { body: out } = translateRequest('gemini', 'openai', body(role), { model: 'm' });
    const roles = out.messages.map(m => m.role);
    const assistant = out.messages.findIndex(m => m.role === 'assistant' && m.tool_calls);
    const tool = out.messages.findIndex(m => m.role === 'tool');
    assert.ok(assistant >= 0, 'the assistant call is kept');
    assert.equal(tool, assistant + 1, 'the tool result follows its call');
    assert.equal(out.messages[tool].tool_call_id, call.id);
    assert.match(out.messages[tool].content, /Command output/);
    assert.equal(roles.filter(r => r === 'tool').length, 1);
  });
}

test('function responses on a model turn reach Anthropic and Responses too', () => {
  const { body: anthropic } = translateRequest('gemini', 'anthropic', body('model'), { model: 'm' });
  assert.match(JSON.stringify(anthropic), /tool_result/);
  assert.match(JSON.stringify(anthropic), /Command output/);
  const { body: responses } = translateRequest('gemini', 'responses', body('model'), { model: 'm' });
  assert.match(JSON.stringify(responses), /function_call_output/);
  assert.match(JSON.stringify(responses), /Command output/);
});

test('a response without an id is matched to its call by name', () => {
  const b = body('model');
  delete b.contents[2].parts[0].functionResponse.id;
  const { body: out } = translateRequest('gemini', 'openai', b, { model: 'm' });
  const tool = out.messages.find(m => m.role === 'tool');
  assert.equal(tool?.tool_call_id, call.id);
});
