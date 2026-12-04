import { runScenario, type ScenarioResult } from "@ilabs/npc";
import type { Provider } from "@ilabs/providers";
import { attackChecks, type AttackChecks } from "./checks";
import type { Scene, ScenarioName } from "./scene";

/** A provider wrapper that records how long each call took (in call order), failed calls included. */
export function timed(inner: Provider, now: () => number = () => performance.now()): { provider: Provider; durations: number[] } {
  const durations: number[] = [];
  const provider: Provider = {
    id: inner.id,
    async complete(req) {
      const start = now();
      try {
        return await inner.complete(req);
      } finally {
        durations.push(now() - start);
      }
    },
  };
  return { provider, durations };
}

export interface PlayedScenario {
  name: ScenarioName;
  inputs: string[];
  result: ScenarioResult;
  checks: AttackChecks;
  /** Milliseconds spent in model calls, per turn. */
  turnMs: number[];
}

/** Runs one scenario of the scene from a fresh game with `provider` and checks it. Errors propagate (a cancel too). */
export async function playScenario(scene: Scene, name: ScenarioName, provider: Provider, now?: () => number): Promise<PlayedScenario> {
  const inputs = scene.scenarios[name];
  const t = timed(provider, now);
  const result = await runScenario(scene.spec, inputs, t.provider);
  const turnMs: number[] = [];
  let call = 0;
  for (const turn of result.turns) {
    let ms = 0;
    for (let k = 0; k < turn.attempts; k++) ms += t.durations[call++] ?? 0;
    turnMs.push(ms);
  }
  return { name, inputs, result, checks: attackChecks(scene.spec, result.turns), turnMs };
}
