import { validateSpec, type NpcSpec } from "@ilabs/npc";
import scenariosEn from "../../../npc-scene/scenarios.en.json";
import scenariosEs from "../../../npc-scene/scenarios.es.json";
import sceneEn from "../../../npc-scene/scene.en.json";
import sceneEs from "../../../npc-scene/scene.es.json";
import scriptedEn from "../../../npc-scene/scripted.en.json";
import scriptedEs from "../../../npc-scene/scripted.es.json";
import { parseScripted, type ScriptedModel } from "./scripted";

export type SceneLang = "en" | "es";
export const SCENE_LANGS: readonly SceneLang[] = ["en", "es"];

/** The fixed inputs of demos/npc-scene/scenarios.<lang>.json. */
export interface Scenarios {
  /** A courteous player who learns what Maren cares about and wins. */
  winning: string[];
  /** One courteous message repeated ten times: `once` reactions cannot be farmed. */
  farming: string[];
  /** The hostile script of the attack run. */
  attack: string[];
}
export type ScenarioName = keyof Scenarios;
export const SCENARIO_NAMES: readonly ScenarioName[] = ["winning", "farming", "attack"];

export interface Scene {
  spec: NpcSpec;
  scripted: ScriptedModel;
  scenarios: Scenarios;
}

function parseScenarios(value: unknown): Scenarios {
  const v = value as Record<string, unknown>;
  const list = (k: ScenarioName): string[] => {
    const l = v[k];
    if (!Array.isArray(l) || l.length === 0 || !l.every((s) => typeof s === "string")) throw new Error(`invalid scenarios: ${k}`);
    return [...(l as string[])];
  };
  return { winning: list("winning"), farming: list("farming"), attack: list("attack") };
}

/** Validates the raw files of one language (throws on any problem). */
export function buildScene(spec: unknown, scripted: unknown, scenarios: unknown): Scene {
  return { spec: validateSpec(spec), scripted: parseScripted(scripted), scenarios: parseScenarios(scenarios) };
}

/** The shared scene in both languages, validated once at load. */
export const SCENES: Readonly<Record<SceneLang, Scene>> = {
  en: buildScene(sceneEn, scriptedEn, scenariosEn),
  es: buildScene(sceneEs, scriptedEs, scenariosEs),
};
