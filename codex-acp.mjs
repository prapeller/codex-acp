#!/usr/bin/env node
import { realpathSync } from 'node:fs';
import { registerHooks } from 'node:module';
import { isAbsolute } from 'node:path';
import { fileURLToPath } from 'node:url';

const launcherPath = fileURLToPath(import.meta.url);

function replaceOnce(source, original, replacement) {
  const pattern = typeof original === 'string' ? new RegExp(RegExp.escape(original), 'g') : original;
  const matches = source.matchAll(pattern);
  const match = matches.next().value;
  if (!match || !matches.next().done) {
    const anchor = typeof original === 'string' ? original.trim().split('\n', 1)[0] : original.source;
    throw new Error(`Installed codex-acp is incompatible with the Codex ACP launcher near ${anchor}`);
  }
  const updated = typeof replacement === 'function' ? replacement(match) : replacement;
  return source.slice(0, match.index) + updated + source.slice(match.index + match[0].length);
}

export function createPendingPromptQueue(equal) {
  const pending = new WeakMap();

  function enqueue(agent, { sessionId, prompt }) {
    let sessions = pending.get(agent);
    if (!sessions) {
      sessions = new Map();
      pending.set(agent, sessions);
    }
    const prompts = sessions.get(sessionId) ?? [];
    // Retrying the same message keeps its place in the queue.
    if (!prompts.some((queued) => equal(queued, prompt))) {
      prompts.push(prompt);
    }
    sessions.set(sessionId, prompts);
    return prompts;
  }

  function clear(agent, sessionId) {
    pending.get(agent)?.delete(sessionId);
  }

  function prepare(agent, params, onTurnStarted) {
    if (!pending.get(agent)?.has(params.sessionId)) return;
    const prompts = enqueue(agent, params);
    if (prompts.length > 1) {
      const prompt = prompts.flatMap((message, index) => [
        { type: 'text', text: `User message ${index + 1} of ${prompts.length}:\n` },
        ...message,
      ]);
      params = { ...params, prompt };
    }
    return {
      params,
      clear: () => clear(agent, params.sessionId),
      onTurnStarted() {
        clear(agent, params.sessionId);
        onTurnStarted?.();
      },
    };
  }

  return { enqueue, prepare, clear };
}

const sessionSupport = String.raw`
import { readFile as readJetBrainsFile, stat as statJetBrainsPath } from "node:fs/promises";
import { isAbsolute as isJetBrainsPathAbsolute, join as jetBrainsPath } from "node:path";

const jetBrainsSessionControls = process.env.CODEX_ACP_JETBRAINS_PLUGIN === "1";
const jetBrainsChatFolders = process.env.CODEX_ACP_CHAT_FOLDERS;
const jetBrainsPendingResumes = new WeakMap();
const jetBrainsUnsentPrompts = (${createPendingPromptQueue.toString()})(isDeepStrictEqual2);
const jetBrainsAccountMismatch = "This chat was created under a different Codex account or workspace. Use Fork Chat to request a branch under the current account.";

async function jetBrainsWorkingFolder(threadId, original, current = original) {
  if (!jetBrainsChatFolders) return current;
  let folder = current;
  if (/^[A-Za-z0-9_-]{1,128}$/.test(threadId)) {
    const saved = await readJetBrainsFile(jetBrainsPath(jetBrainsChatFolders, threadId + ".json"), "utf8").catch((error) => {
      if (error.code === "ENOENT") return null;
      throw error;
    });
    if (saved !== null) {
      const { original: previous, folder: replacement } = JSON.parse(saved);
      if (previous === original || previous === current) folder = replacement;
    }
  }
  const info = typeof folder === "string" && isJetBrainsPathAbsolute(folder)
    ? await statJetBrainsPath(folder).catch(() => null) : null;
  if (!info?.isDirectory()) {
    throw RequestError.invalidRequest(void 0, "The chat's working folder is unavailable. Open it from Codex History to choose another folder.");
  }
  return folder;
}

function jetBrainsInitialOptions(params, newSession = false) {
  if (!jetBrainsSessionControls) return params;
  const existing = params.configOptions ?? [];
  const options = [...existing];
  const savedModel = process.env.CODEX_ACP_PREFERRED_MODEL;
  if (newSession && savedModel && !options.some(({ configId }) => configId === MODEL_CONFIG_ID || configId === REASONING_EFFORT_CONFIG_ID)) {
    if (savedModel.includes("[")) {
      const { model, effort } = ModelId.fromString(savedModel);
      options.push({ configId: MODEL_CONFIG_ID, value: model }, { configId: REASONING_EFFORT_CONFIG_ID, value: effort });
    } else {
      options.push({ configId: MODEL_CONFIG_ID, value: savedModel });
    }
  }
  const savedMode = process.env.CODEX_ACP_PREFERRED_MODE;
  if (savedMode && !options.some(({ configId }) => configId === MODE_CONFIG_ID)) {
    options.push({ configId: MODE_CONFIG_ID, value: savedMode });
  }
  return options.length === existing.length ? params : { ...params, configOptions: options };
}

function jetBrainsResumeRejection(error) {
  if (error?.data?.reason === "thread_active_writer") {
    return "Message queued. Close this session in the other Codex client, then retry or send your next message here.";
  }
  if (error?.data?.reason === "thread_account_mismatch" ||
      (typeof error?.message === "string" && error.message.includes("created with a different ChatGPT account or workspace"))) {
    return jetBrainsAccountMismatch;
  }
}

function deferJetBrainsResume(agent, params, notice) {
  let pending = jetBrainsPendingResumes.get(agent);
  if (!pending) {
    pending = new Map();
    jetBrainsPendingResumes.set(agent, pending);
  }
  pending.set(params.sessionId, { params, notice });
}

async function attachJetBrainsSession(agent, sessionId, signal) {
  const pending = jetBrainsPendingResumes.get(agent)?.get(sessionId);
  if (!pending) return;
  signal?.throwIfAborted();
  pending.attach ??= (async () => {
    const response = await agent.resumeSession(pending.params, true);
    await agent.captureSessionSetupPublication(sessionId)();
    if (response.configOptions?.length) {
      await new ACPSessionConnection(agent.connection, sessionId).update({
        sessionUpdate: "config_option_update",
        configOptions: response.configOptions
      });
    }
  })().finally(() => { pending.attach = undefined; });
  await pending.attach;
  signal?.throwIfAborted();
}

`;

const fileReferencesSupport = String.raw`
import { statSync as statReferenceFile } from "node:fs";
import {
  isAbsolute as isReferencePathAbsolute,
  relative as relativeReferencePath,
  resolve as resolveReferencePath,
  sep as referencePathSeparator
} from "node:path";
import { fileURLToPath as referenceFileURLToPath, pathToFileURL as referencePathToFileURL } from "node:url";

const jetBrainsMarkdownLink = /(?<![!\\])\[(?:\\.|[^\]\\\r\n])+\]\((?:<((?:\\.|[^>\\\r\n])+)>|((?:\\.|[^\s()\\])+))\)/;
const jetBrainsMarkdownLinkAt = new RegExp(jetBrainsMarkdownLink.source, "y");

function readJetBrainsMarkdownLink(text, index) {
  jetBrainsMarkdownLinkAt.lastIndex = index;
  const match = jetBrainsMarkdownLinkAt.exec(text);
  if (match) return match;

  // A local link can straddle deltas. Only hold back the current line.
  const remaining = text.slice(index, index + MAX_CITATION_LENGTH);
  if (remaining.length < text.length - index || /[\r\n]/.test(remaining)) return null;
  const bracket = remaining.indexOf("]");
  if (bracket < 0 || bracket === remaining.length - 1) return "partial";
  return remaining[bracket + 1] === "(" && !remaining.includes(")", bracket + 2) ? "partial" : null;
}

function jetBrainsFileLocation(destination, cwd) {
  const target = destination.replace(/\\([\\()<>])/g, "$1");
  const suffix = /(?::(\d+)(?::\d+)?|#L(\d+)(?:-L\d+)?)$/.exec(target);
  const line = Number(suffix?.[1] ?? suffix?.[2]);
  const file = suffix ? target.slice(0, suffix.index) : target;
  if (!file || /^(?:#|\/\/|\\\\)/.test(file)) return null;

  try {
    let absolutePath;
    if (file.startsWith("file:")) {
      const uri = new URL(file);
      if (uri.hostname && uri.hostname !== "localhost") return null;
      absolutePath = referenceFileURLToPath(uri);
    } else {
      if (!isReferencePathAbsolute(file) && /^[A-Za-z][\w+.-]*:/.test(file)) return null;
      absolutePath = resolveReferencePath(cwd, decodeURIComponent(file));
    }
    if (!statReferenceFile(absolutePath, { throwIfNoEntry: false })?.isFile()) return null;
    const location = { path: absolutePath };
    if (Number.isInteger(line) && line > 0 && line <= 4294967295) location.line = line;
    return location;
  } catch {
    // Unavailable files and malformed destinations do not interrupt the chat.
    return null;
  }
}

function jetBrainsPathLabel(location, projectRoot) {
  const relative = relativeReferencePath(projectRoot, location.path);
  const inProject = relative && relative !== ".." &&
    !relative.startsWith(".." + referencePathSeparator) && !isReferencePathAbsolute(relative);
  const path = inProject ? relative.split(referencePathSeparator).join("/") : location.path;
  if (jetBrainsSessionControls) {
    const url = referencePathToFileURL(location.path);
    if (location.line !== undefined) url.hash = "L" + location.line;
    const name = path.replace(/([\\\[\]*_\x60~<>])/g, "\\$1");
    const link = "[" + name + "](<" + url.href + ">)";
    return location.line === undefined ? link : link + ":" + location.line;
  }
  const label = location.line === undefined ? path : path + ":" + location.line;
  const ticks = label.match(/\x60+/g) ?? [];
  if (ticks.length === 0) return "\x60" + label + "\x60";
  const fence = "\x60".repeat(1 + Math.max(...ticks.map((run) => run.length)));
  return fence + " " + label + " " + fence;
}

function createJetBrainsAnswerStream(projectRoot) {
  // ACP 2.14 processes heartbeat blocks and file citations in the same stream.
  const stream = typeof AgentMessageTextStream === "function" ? new AgentMessageTextStream() : new FileCitationStream();
  const citations = stream instanceof FileCitationStream ? stream : stream.streams.find((step) => step instanceof FileCitationStream);
  citations.jetBrainsProjectRoot = projectRoot;
  return stream;
}

function renderJetBrainsAnswer(text, cwd, projectRoot) {
  const stream = createJetBrainsAnswerStream(projectRoot);
  return stream.push(text, cwd) + stream.flush(cwd);
}

`;

function patchBridge(source) {
  const usesJetBrainsPlugin = process.env.CODEX_ACP_JETBRAINS_PLUGIN === '1';
  if (usesJetBrainsPlugin) {
    source = replaceOnce(source,
      '      modes: state.agentMode.toSessionModeState(state.clientCapabilities.airClient, state.availableAgentModes),',
      `      _meta: { codexAcpCommands: this.availableCommands.getBuiltinCommands(state.clientCapabilities.airClient) },
      modes: state.agentMode.toSessionModeState(state.clientCapabilities.airClient, state.availableAgentModes),`);

    // The first turn has no fork point, but a rewind can remove it and leave an empty thread.
    source = replaceOnce(source, `  /** The first item of each turn after the first one. */
  turnStarts = /* @__PURE__ */ new WeakMap();
  observe(turnId, item) {
    if (turnId === this.turnId) return;
    if (this.turnId !== null) this.turnStarts.set(item, turnId);
    this.turnId = turnId;
  }`, `  firstTurnId = null;
  turnStarts = /* @__PURE__ */ new WeakMap();
  observe(turnId, item) {
    if (turnId === this.turnId) return;
    this.firstTurnId ??= turnId;
    this.turnStarts.set(item, turnId);
    this.turnId = turnId;
  }`);
    source = replaceOnce(source,
      '    return turnId === void 0 ? null : turnStartCursor(turnId, item, updates);',
      `    if (turnId === void 0) return null;
    const cursor = turnStartCursor(turnId, item, updates);
    return cursor !== null && turnId === this.firstTurnId ? { ...cursor, capabilities: {} } : cursor;`);
    source = replaceOnce(source, '      rewindable: false,', '      rewindable: isRewindableThread(read.thread),');
    const rewindCapability = /^  (supports(?:Air)?SessionRewind)\(\) \{$/m.exec(source);
    if (!rewindCapability) {
      throw new Error('Installed codex-acp has no compatible session rewind capability');
    }
    const supportsRewind = `this.${rewindCapability[1]}()`;
    source = replaceOnce(source,
      '    if (cursor !== null && clientSupportsCursors(this.clientCapabilities)) {',
      `    if (cursor !== null && (cursor.capabilities.fork || sessionState.rewindable && ${supportsRewind})
        && clientSupportsCursors(this.clientCapabilities)) {`);
    source = replaceOnce(source,
      '  cursorForClient(cursor, sessionState) {',
      `  cursorForClient(cursor, sessionState) {
    const update = this.upstreamCursorForClient(cursor, sessionState);
    if (!update.capabilities?.rewind) return update;
    return { ...update, _meta: { ...update._meta, codexAcpRewind: {} } };
  }
  upstreamCursorForClient(cursor, sessionState) {`);
    // The local composer owns its prompt row. Return the actual turn's cursor with its prompt response.
    const promptCall = 'this.promptAfterReservation(params, signal, onTurnStarted, insertion)';
    const promptResult = `      const promptRewind = {};
      const response = await this.promptAfterReservation(params, signal, onTurnStarted, insertion, promptRewind);
      if (promptRewind.cursorId !== void 0) {
        response._meta = { ...response._meta, codexAcpRewindCursorId: promptRewind.cursorId };
      }`;
    if (source.includes('      return await ' + promptCall + ';')) {
      source = replaceOnce(source, '      return await ' + promptCall + ';', promptResult + '\n      return response;');
    } else {
      source = replaceOnce(source, '      const response = await ' + promptCall + ';', promptResult);
    }
    source = replaceOnce(source,
      '            const cursor = sessionState.hasTurn && !adopted;',
      `            const firstTurn = !sessionState.hasTurn;
            const canRewind = !adopted && sessionState.rewindable && ${supportsRewind};
            const cursor = !adopted && (!firstTurn || canRewind);
            if (canRewind && promptRewind) promptRewind.cursorId = cursorIdForTurn(turnId);`);
    source = replaceOnce(source, `            if (cursor && liveCursorAnchor !== null && this.protocolVersion === 1) {
              const cursorUpdate = forkCursorUpdate(turnId, liveCursorAnchor);`,
      `            if (cursor && (liveCursorAnchor !== null || canRewind) && this.protocolVersion === 1) {
              const cursorUpdate = forkCursorUpdate(turnId, firstTurn ? null : liveCursorAnchor);
              if (firstTurn) cursorUpdate.capabilities = {};`);
    source = replaceOnce(source,
      'async function resolveCursorTurn(cursorId, threadId, codexClient, historyUpdates) {',
      'async function resolveCursorTurn(cursorId, threadId, codexClient, historyUpdates, allowFirstTurn) {');
    source = replaceOnce(source, '      if (previous === null) {\n        throw RequestError.invalidParams({ cursorId },',
      '      if (previous === null && !allowFirstTurn) {\n        throw RequestError.invalidParams({ cursorId },');
    source = replaceOnce(source, 'turn.status === "inProgress" || previous.status === "inProgress"',
      'turn.status === "inProgress" || previous?.status === "inProgress"');
    source = replaceOnce(source, 'return { turnId, previousTurnId: previous.id };', 'return { turnId, previousTurnId: previous?.id };');
    source = replaceOnce(source, '  resolveSessionCursorTurn(sessionId, cursorId) {',
      '  resolveSessionCursorTurn(sessionId, cursorId, allowFirstTurn = false) {');
    const cursorUpdates = 'this.codexAcpClient.appServerClient, this.turnStartUpdates);';
    if (source.includes(cursorUpdates)) {
      source = replaceOnce(source, cursorUpdates, 'this.codexAcpClient.appServerClient, this.turnStartUpdates, allowFirstTurn);');
    } else {
      const replayUpdates = 'async (item) => item.type === "userMessage" ? this.replayedUserMessageUpdates(item, this.capabilities) : []';
      source = replaceOnce(source, replayUpdates + '\n    );', replayUpdates + ',\n      allowFirstTurn\n    );');
    }
    const rewindCall = '    return await this.runWithProcessCheck(() => rewindSession(params, {';
    source = replaceOnce(source, rewindCall, '    let remainingTurns;\n' + rewindCall);
    source = replaceOnce(source,
      '      resolveCursorTurn: (cursorId) => this.resolveSessionCursorTurn(sessionId, cursorId),',
      `      resolveCursorTurn: async (cursorId) => {
        const target = await this.resolveSessionCursorTurn(sessionId, cursorId, true);
        remainingTurns = target.previousTurnId !== void 0;
        return target;
      },`);
    source = replaceOnce(source,
      /^        (?:const \w+ = )?this\.clientDelivery\.entities\.rewind\(sessionId, cursorId\);$/gm,
      ([line]) => line + '\n        sessionState.hasTurn = remainingTurns;');

    source = replaceOnce(source, `  createAvailableCommands(client) {`, `  async jetBrainsPluginStatus({ sessionId, cwd }) {
    if (this.providerUpdate !== null) await this.waitForProviderUpdate();
    await this.ensureAppServer();
    const { account, requiresOpenaiAuth } = await this.runWithProcessCheck(() => this.codexAcpClient.getAccount());
    let rateLimits;
    if (account || !requiresOpenaiAuth) {
      try {
        const response = await this.runWithProcessCheck(() => this.codexAcpClient.getRateLimits());
        rateLimits = createRateLimitsMap(response);
      } catch (error) {
        logger.error('Failed to load Codex status limits', error);
      }
    }
    let session = this.sessions.get(sessionId);
    if (!session && sessionId && cwd) {
      try {
        const metadata = await this.runWithProcessCheck(() => this.codexAcpClient.readSessionOptions({ sessionId, cwd }));
        session = { ...this.createSessionOptionState(metadata), sessionId, cwd };
      } catch (error) {
        logger.error('Failed to load saved session settings for Codex status', error);
      }
    }
    const message = session
      ? this.availableCommands.buildStatusMessage({ ...session, account, rateLimits })
      : this.availableCommands.formatRateLimitLines(rateLimits).join('  \\n');
    return {
      message,
      account: this.availableCommands.formatAccountInfo(account),
      workspace: account?.type === 'chatgpt' ? account.workspaceName : null,
      signedIn: account !== null,
      hasSessionDetails: session !== void 0
    };
  }
  async jetBrainsCliSessionSaved(sessionId) {
    if (this.providerUpdate !== null) await this.waitForProviderUpdate();
    await this.ensureAppServer();
    try {
      const thread = await this.runWithProcessCheck(() => this.codexAcpClient.readSessionHistoryMetadata(sessionId));
      if (!thread.path) return { saved: false };
      const file = await statJetBrainsPath(thread.path).catch((error) => {
        if (error.code === 'ENOENT') return null;
        throw error;
      });
      return { saved: file?.isFile() === true };
    } catch (error) {
      if (error?.code === RESOURCE_NOT_FOUND_CODE || isUnknownThreadError(error) ||
          isThreadNotFoundError(error) || isMissingRolloutError(error)) return { saved: false };
      throw error;
    }
  }
  createAvailableCommands(client) {`);
    const route = '.onRequest(methods.agent.logout, (ctx) => getAgent().logout(ctx.params))';
    source = replaceOnce(source, route, route +
      '.onRequest("_codex_acp/status", external_exports.object({ sessionId: external_exports.string().optional(), cwd: external_exports.string().optional() }), (ctx) => getAgent().jetBrainsPluginStatus(ctx.params))' +
      '.onRequest("_codex_acp/cli_session_saved", external_exports.object({ sessionId: external_exports.string() }), (ctx) => getAgent().jetBrainsCliSessionSaved(ctx.params.sessionId))');
  }
  for (const [name, state, count] of [['models', 'modelState', 3], ['modes', 'modeState', 4]]) {
    const option = `${name}: ${state},\n`;
    if (source.split(option).length !== count + 1) {
      throw new Error('Installed codex-acp is incompatible with the session controls');
    }
    source = source.replaceAll(option, `${name}: jetBrainsSessionControls && this.protocolVersion === 1 ? void 0 : ${state},\n`);
  }
  let projectCwd = '';
  if (usesJetBrainsPlugin && process.env.CODEX_ACP_PROJECT_ID) {
    const projectId = process.env.CODEX_ACP_PROJECT_ID;
    const cwd = process.env.CODEX_ACP_PROJECT_CWD;
    if (!cwd || !isAbsolute(cwd)) {
      throw new Error('A Codex project chat requires an absolute working folder');
    }
    projectCwd = `\n    params = { ...params, cwd: ${JSON.stringify(cwd)} };`;
    const threadStart = '    const response = await this.codexClient.threadStart({';
    source = replaceOnce(source, threadStart, threadStart + `\n      projectId: ${JSON.stringify(projectId)},`);
  }
  source = replaceOnce(source, `  async newSession(params) {
    if (this.providerUpdate !== null) {`, `  async newSession(params) {
    params = jetBrainsInitialOptions(params, true);${projectCwd}
    if (this.providerUpdate !== null) {`);
  if (usesJetBrainsPlugin) {
    source = replaceOnce(source,
      /^  async resumeSession\(params\) \{\n(    return this\.trackExistingSessionOpen[^\n]*this\.resumeSessionOnce\(params\)[^\n]*this\.resumeSessionOnce\(params\)[^\n]*)\n  \}\n  async resumeSessionOnce\(params\) \{$/gm,
      ([, resume]) => `  async resumeSession(params, requireWriter = false) {
${resume.replaceAll('this.resumeSessionOnce(params)', 'this.resumeSessionOnce(params, requireWriter)')}
  }
  async resumeSessionOnce(params, requireWriter) {`);
    source = replaceOnce(source, `    logger.log("Resuming session...", { sessionId: params.sessionId });
    const [sessionId, modelState, modeState] = await this.getOrCreateSession(params);`, `    logger.log("Resuming session...", { sessionId: params.sessionId });
    let restored;
    let recordedCwd;
    let cwd = params.cwd;
    try {
      const thread = await this.runWithProcessCheck(() => this.codexAcpClient.readSessionHistoryMetadata(params.sessionId));
      recordedCwd = thread.cwd;
      cwd = await jetBrainsWorkingFolder(params.sessionId, recordedCwd);
      if (typeof cwd !== "string" || !isJetBrainsPathAbsolute(cwd)) {
        throw new Error("The saved Codex session does not have an absolute working directory");
      }
      restored = await this.getOrCreateSession(jetBrainsInitialOptions({ ...params, cwd }));
    } catch (error) {
      const notice = this.protocolVersion === 1 ? jetBrainsResumeRejection(error) : void 0;
      if (!notice) throw error;
      if (requireWriter === true) {
        throw RequestError.invalidRequest({ jetBrainsResumeNotice: true, retryable: notice !== jetBrainsAccountMismatch }, notice);
      }
      // Keep the connection available so a prompt or settings change can retry the writer lock.
      deferJetBrainsResume(this, params, notice === jetBrainsAccountMismatch ? notice : void 0);
      if (jetBrainsSessionControls) {
        try {
          // Read the saved session's options without acquiring its writer lock.
          const { configOptions } = await this.sessionOptions({ ...params, cwd });
          return configOptions ? { configOptions } : {};
        } catch (optionsError) {
          logger.error("Could not read Codex options while session resume was deferred", optionsError);
        }
      }
      return {};
    }
    jetBrainsPendingResumes.get(this)?.delete(params.sessionId);
    const [sessionId, modelState, modeState] = restored;
    this.getSessionState(sessionId).jetBrainsRecordedCwd = recordedCwd;`);
    source = replaceOnce(source, `  async promptAfterReservation(params, signal, onTurnStarted, insertion) {`, `  async promptAfterReservation(params, signal, onTurnStarted, insertion, promptRewind) {
    try {
      await attachJetBrainsSession(this, params.sessionId, signal);
    } catch (error) {
      if (!error?.data?.jetBrainsResumeNotice) throw error;
      signal?.throwIfAborted();
      if (error.data.retryable && insertion === void 0 && params.prompt.length) {
        jetBrainsUnsentPrompts.enqueue(this, params);
      }
      const notice = error.message.replace(/^Invalid request: /, "");
      await new ACPSessionConnection(this.connection, params.sessionId).update(createAgentTextMessageChunk(notice));
      return { stopReason: "end_turn" };
    }`);
    source = replaceOnce(source, `  async setSessionMode(_params) {`, `  async setSessionMode(_params) {
    await attachJetBrainsSession(this, _params.sessionId);`);
    source = replaceOnce(source, `  async setSessionConfigOption(params) {`, `  async setSessionConfigOption(params) {
    await attachJetBrainsSession(this, params.sessionId);`);
    source = replaceOnce(source, `  async unstable_setSessionModel(params) {`, `  async unstable_setSessionModel(params) {
    await attachJetBrainsSession(this, params.sessionId);`);
    source = replaceOnce(source, `  async closeSessionOnce(params, disconnected) {`, `  async closeSessionOnce(params, disconnected) {
    const pending = jetBrainsPendingResumes.get(this)?.get(params.sessionId);
    jetBrainsPendingResumes.get(this)?.delete(params.sessionId);
    jetBrainsUnsentPrompts.clear(this, params.sessionId);
    await pending?.attach?.catch(() => {});`);
    source = replaceOnce(source, `  captureSessionSetupPublication(sessionId) {
    const session = this.sessions.get(sessionId);
    const release = this.clientDelivery.captureSessionSetupRelease(sessionId);
    return async () => {
      release();`, `  captureSessionSetupPublication(sessionId) {
    const session = this.sessions.get(sessionId);
    const release = this.clientDelivery.captureSessionSetupRelease(sessionId);
    return async () => {
      release();
      const notice = this.sessions.has(sessionId) ? void 0 : jetBrainsPendingResumes.get(this)?.get(sessionId)?.notice;
      if (notice) {
        await new ACPSessionConnection(this.connection, sessionId).update(createAgentTextMessageChunk(notice)).catch((error) => {
          logger.error("Could not display the Codex account notice", error);
        });
      }`);
  }
  source = replaceOnce(source, `  push(delta, cwd) {
    const text = this.pending + delta;
    let output2 = "";
    let index = 0;
    while (index < text.length) {`, `  push(delta, cwd) {
    const text = this.pending + delta;
    let output2 = "";
    let index = 0;
    while (index < text.length) {
      const suffix = this.jetBrainsRenderedLineSuffix;
      if (suffix !== void 0) {
        const end = index + suffix.length;
        const following = text.slice(index, end);
        // Wait for the next chunk before deciding whether the line number is repeated.
        if (end >= text.length && suffix.startsWith(following)) break;
        this.jetBrainsRenderedLineSuffix = void 0;
        if (following === suffix && !/[0-9]/.test(text[end])) {
          index = end;
          continue;
        }
      }`);
  source = replaceOnce(source, `  flush() {
    const rest = this.pending;
    this.pending = "";
    return rest;`, `  flush() {
    const rest = this.pending === this.jetBrainsRenderedLineSuffix ? "" : this.pending;
    this.pending = "";
    this.jetBrainsRenderedLineSuffix = void 0;
    return rest;`);
  source = replaceOnce(source, `      const before = index > 0 ? text[index - 1] : this.previous;`, `      const before = index > 0 ? text[index - 1] : this.previous;
      if (this.jetBrainsProjectRoot !== void 0 && this.codeRun === 0 &&
          char === "[" && before !== "!" && before !== "\\\\") {
        const match = readJetBrainsMarkdownLink(text, index);
        if (match === "partial") break;
        if (match !== null) {
          const location = jetBrainsFileLocation(match[1] ?? match[2], cwd);
          output2 += location ? jetBrainsPathLabel(location, this.jetBrainsProjectRoot) : match[0];
          if (jetBrainsSessionControls && location?.line !== void 0) {
            this.jetBrainsRenderedLineSuffix = ":" + location.line;
          }
          index += match[0].length;
          continue;
        }
      }`);
  source = replaceOnce(source, `        output2 += markdownFileLink(citation.path, cwd);`, `        const location = this.jetBrainsProjectRoot === void 0 ? null : jetBrainsFileLocation(citation.path, cwd);
        output2 += location ? jetBrainsPathLabel(location, this.jetBrainsProjectRoot) : markdownFileLink(citation.path, cwd);`);
  if (source.includes('var AgentMessageTextStream = class {')) {
    source = replaceOnce(source, `      stream = new AgentMessageTextStream();`,
      `      stream = this.session.protocolVersion === 1 ? createJetBrainsAnswerStream(this.sessionState.cwd) : new AgentMessageTextStream();`);
    source = replaceOnce(source, `    const text = stream ? stream.flush(cwd) : renderAgentMessageText(item.text, cwd);`,
      `    const renderText = this.session.protocolVersion === 1 ? renderJetBrainsAnswer : renderAgentMessageText;
    const text = stream ? stream.flush(cwd) : renderText(item.text, cwd, this.sessionState.cwd);`);
    source = replaceOnce(source, `        const text = renderAgentMessageText(item.text, sessionState.cwd);`,
      `        const renderText = this.protocolVersion === 1 ? renderJetBrainsAnswer : renderAgentMessageText;
        const text = renderText(item.text, sessionState.cwd, sessionState.cwd);`);
  } else {
    source = replaceOnce(source, `      citations = new FileCitationStream();
      streams.agentMessageCitations.set(event.itemId, citations);`,
      `      citations = this.session.protocolVersion === 1 ? createJetBrainsAnswerStream(this.sessionState.cwd) : new FileCitationStream();
      streams.agentMessageCitations.set(event.itemId, citations);`);
    source = replaceOnce(source, `    const text = citations ? citations.flush() : renderFileCitations(item.text, this.workingDirectory(threadId));`, `    const renderText = this.session.protocolVersion === 1 ? renderJetBrainsAnswer : renderFileCitations;
    const text = citations ? citations.flush() : renderText(item.text, this.workingDirectory(threadId), this.sessionState.cwd);`);
    source = replaceOnce(source, `          content: { type: "text", text: renderFileCitations(item.text, sessionState.cwd) },`, `          content: { type: "text", text: (this.protocolVersion === 1 ? renderJetBrainsAnswer : renderFileCitations)(item.text, sessionState.cwd, sessionState.cwd) },`);
  }
  source = replaceOnce(source, `    const sessionState = this.getSessionState(params.sessionId);
    const clearing = sessionState.promptSuggestions?.clear();`, `    const sessionState = this.getSessionState(params.sessionId);
    if (this.protocolVersion === 1 && jetBrainsChatFolders) {
      const cwd = await jetBrainsWorkingFolder(params.sessionId, sessionState.jetBrainsRecordedCwd ?? sessionState.cwd, sessionState.cwd);
      if (cwd !== sessionState.cwd) {
        const client = this.codexAcpClient;
        await this.runWithProcessCheck(() => client.appServerClient.threadSettingsUpdate({ threadId: params.sessionId, cwd }), client);
        sessionState.cwd = cwd;
      }
    }
    const pending = this.protocolVersion === 1 && insertion === void 0
      ? jetBrainsUnsentPrompts.prepare(this, params, onTurnStarted) : void 0;
    if (pending) {
      params = pending.params;
      onTurnStarted = pending.onTurnStarted;
    }
    const clearing = sessionState.promptSuggestions?.clear();`);
  // Clear queued prompts only on the successful command path, after any cancellation check.
  source = replaceOnce(source, `        return {
          stopReason: "end_turn",
          usage: this.buildPromptUsage(sessionState)`, `        pending?.clear();
        return {
          stopReason: "end_turn",
          usage: this.buildPromptUsage(sessionState)`);

  source = replaceOnce(source, `  return patch.hunks.map((hunk) => {
    const { oldText, newText } = hunkTexts(hunk.lines);
    return { type: "diff", oldText, newText, path: targetPath, _meta: { kind: "update" } };
  });`, String.raw`  if (!path.isAbsolute(change.path) || !patch.hunks.length) {
    throw new Error("A full preview needs a local file and a text patch");
  }
  const metadata = { kind: "update", ...(movePath === null ? {} : { previousPath: change.path }) };
  try {
    const stat = fs.statSync(change.path);
    if (!stat.isFile() || stat.size > DIFF_PATCH_MAX_BYTES) {
      throw new Error("The file is unavailable for a full preview");
    }
    const oldText = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(fs.readFileSync(change.path));
    if (!fitsDiffLimit(oldText) || oldText.includes("\0")) {
      throw new Error("The original file cannot be shown in full");
    }
    const lines = oldText.match(/[^\n]*\n|[^\n]+$/g) ?? [];
    const updated = [];
    let cursor = 0;
    for (const hunk of patch.hunks) {
      const start = hunk.oldStart - 1;
      const end = start + hunk.oldLines;
      const fragment = hunkTexts(hunk.lines);
      if (!Number.isSafeInteger(start) || start < cursor || end > lines.length ||
          lines.slice(start, end).join("") !== fragment.oldText) {
        throw new Error("The patch does not match the current file");
      }
      updated.push(lines.slice(cursor, start).join(""), fragment.newText);
      cursor = end;
    }
    updated.push(lines.slice(cursor).join(""));
    const newText = updated.join("");
    if (!fitsDiffLimit(newText)) {
      throw new Error("The updated file cannot be shown in full");
    }
    return [{ type: "diff", oldText, newText, path: targetPath, _meta: metadata }];
  } catch (error) {
    if (!process.env.CODEX_ACP_JETBRAINS_PLUGIN) throw error;
    const fragments = patch.hunks.map((hunk) => hunkTexts(hunk.lines));
    const lines = patch.hunks.flatMap((hunk) => hunk.lines);
    return [{ type: "diff", path: targetPath,
      oldText: fragments.map((fragment) => fragment.oldText).join("\n"),
      newText: fragments.map((fragment) => fragment.newText).join("\n"),
      _meta: { ...metadata, partial: true, added: lines.filter((line) => line.startsWith("+")).length,
        removed: lines.filter((line) => line.startsWith("-")).length }
    }];
  }`);

  source = replaceOnce(source, `  async handleFileChange(params) {
    const decisions = fileChangeDecisionOptions();
    try {`, `  async handleFileChange(params) {
    const decisions = fileChangeDecisionOptions().filter(({ option }) => option.kind !== "allow_always");
    try {
      const item = this.permissionContext.fileChange(params.threadId, params.itemId);
      if (item?.changes.length !== 1) {
        logger.log("File approval requires exactly one file per apply_patch call");
        return { decision: "cancel" };
      }
      const preview = createPatchContent(item.changes[0], this.renderer.capabilities.diffPatchFormat);
      if (preview.length !== 1 || preview[0]._meta?.partial) {
        logger.log("Cancelled file approval because a complete diff is unavailable");
        return { decision: "cancel" };
      }`);

  source = replaceOnce(source, `        toolCall: this.renderer.renderPermissionToolCall(FileChangeReporter.permission(
          params,
          this.permissionContext.fileChange(params.threadId, params.itemId)
        )),`, `        toolCall: this.renderer.renderPermissionToolCall({
          ...FileChangeReporter.permission(params, item),
          result: preview
        }),`);
  return source + "\n" + sessionSupport + fileReferencesSupport;
}

async function runLauncher() {
  const bridgeUrl = import.meta.resolve('@agentclientprotocol/codex-acp');
  process.argv[1] = fileURLToPath(bridgeUrl);

  if (process.argv[2] !== 'cli') {
    registerHooks({
      load(url, context, nextLoad) {
        const loaded = nextLoad(url, context);
        if (url !== bridgeUrl) return loaded;
        return { ...loaded, source: patchBridge(Buffer.from(loaded.source).toString('utf8')) };
      },
    });
  }

  await import(bridgeUrl);
}

if (import.meta.main ?? (process.argv[1] && realpathSync(process.argv[1]) === realpathSync(launcherPath))) {
  await runLauncher();
}
