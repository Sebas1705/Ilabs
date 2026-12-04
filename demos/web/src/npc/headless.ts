// Everything scripts/npc-ollama.mjs needs, with no React: the script loads this file through Vite's module runner so
// it runs the very scene, Ollama adapter and checks of the web page.
export { SCENES, SCENARIO_NAMES, SCENE_LANGS } from "./scene";
export { playScenario } from "./play";
export { OllamaProvider, ollamaFetch, checkOllamaEndpoint, validModelName, OLLAMA_DEFAULT_MODEL } from "./ollama";
export { ScriptedProvider } from "./scripted";
