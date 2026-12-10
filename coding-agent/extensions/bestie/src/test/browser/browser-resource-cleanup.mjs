/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { rm, lstat } from 'node:fs/promises';
import { performance } from 'node:perf_hooks';

const labels = ['websocket', 'browser-process', 'http-server', 'profile', 'input'];
const deadlineError = new Error('Cleanup deadline');

// Only caller-owned resources belong here. This does not establish process-tree
// or network-namespace closure. The caller owns memoization, including failures.
export async function cleanupBrowserResources({ socket, firefox, foreign, profile, lines }, timeoutMillis = 10000) {
    if (!Number.isInteger(timeoutMillis) || timeoutMillis <= 0 || timeoutMillis > 10000) {
        throw new RangeError('Invalid cleanup timeout');
    }
    const deadline = performance.now() + timeoutMillis;
    const failures = new Set();
    const attempt = async (label, action) => {
        try {
            await action();
            if (performance.now() >= deadline) {
                throw deadlineError;
            }
        } catch {
            failures.add(label);
        }
    };
    if (socket != null) {
        await attempt('websocket', () => closeSocket(socket, deadline));
    }
    if (firefox != null) {
        await attempt('browser-process', () => closeBrowser(firefox, deadline));
    }
    if (foreign != null) {
        await attempt('http-server', () => closeServer(foreign, deadline));
    }
    if (profile != null) {
        await attempt('profile', async () => {
            await bounded(rm(profile, { recursive: true, force: true }), deadline);
            await bounded(lstat(profile).then(() => { throw new Error('Profile remains'); }, error => {
                if (error.code !== 'ENOENT') {
                    throw error;
                }
            }), deadline);
        });
    }
    if (lines != null) {
        await attempt('input', async () => {
            const result = lines.close();
            if (result && typeof result.then === 'function') {
                await bounded(result, deadline);
            }
        });
    }
    return { status: failures.size ? 'failed' : 'passed', failures: labels.filter(label => failures.has(label)) };
}

async function bounded(promise, deadline) {
    let timer;
    const observed = Promise.resolve(promise);
    // The operation may already have started even if no budget remains.
    observed.catch(() => {});
    try {
        if (performance.now() >= deadline) {
            throw deadlineError;
        }
        const result = await Promise.race([
            observed,
            new Promise((resolve, reject) => {
                const remaining = deadline - performance.now();
                if (remaining <= 0) {
                    reject(deadlineError);
                } else {
                    timer = setTimeout(() => reject(deadlineError), remaining);
                }
            })
        ]);
        if (performance.now() >= deadline) {
            throw deadlineError;
        }
        return result;
    } finally {
        clearTimeout(timer);
    }
}

function listen(target, event, listener) {
    if (typeof target.addEventListener === 'function') {
        target.addEventListener(event, listener);
        return () => target.removeEventListener(event, listener);
    }
    (target.on ?? target.once).call(target, event, listener);
    return () => target.off(event, listener);
}

async function closeSocket(socket, deadline) {
    if (socket.readyState === 3) {
        return;
    }
    let remove = () => {};
    let removeError = () => {};
    let failed = false;
    try {
        const closed = new Promise((resolve, reject) => {
            try {
                if (typeof socket.addEventListener === 'function' || typeof socket.on === 'function' || typeof socket.once === 'function') {
                    remove = listen(socket, 'close', resolve);
                    removeError = listen(socket, 'error', error => { failed = true; reject(error); });
                }
            } catch (error) {
                failed = true;
                reject(error);
            }
        });
        closed.catch(() => {});
        socket.close();
        if (socket.readyState !== 3) {
            await bounded(closed, deadline);
        }
        if (failed) {
            throw new Error('Socket cleanup failed');
        }
    } finally {
        remove();
        removeError();
    }
}

function dead(child) {
    return Number.isInteger(child.exitCode)
        || (typeof child.signalCode === 'string' && child.signalCode.length > 0);
}

async function closeBrowser(child, deadline) {
    if (dead(child)) {
        return;
    }
    let removeExit = () => {};
    let removeError = () => {};
    let failed = false;
    try {
        // Subscribe before either signal: even synchronous mock exits cannot be lost.
        const exited = new Promise((resolve, reject) => {
            try {
                removeExit = listen(child, 'exit', resolve);
                removeError = listen(child, 'error', error => { failed = true; reject(error); });
            } catch (error) {
                failed = true;
                reject(error);
            }
        });
        // An early error must remain handled even if kill itself throws.
        exited.catch(() => {});
        try {
            child.kill('SIGTERM');
            if (!dead(child)) {
                await bounded(exited, Math.min(deadline, performance.now() + 5000));
            }
        } catch (error) {
            failed = failed || error !== deadlineError || performance.now() >= deadline;
        }
        if (!dead(child)) {
            try {
                child.kill('SIGKILL');
                if (!dead(child)) {
                    await bounded(exited, deadline);
                }
            } catch {
                failed = true;
            }
        }
        if (failed || !dead(child)) {
            throw new Error('Browser cleanup failed');
        }
    } finally {
        removeExit();
        removeError();
    }
}

async function closeServer(server, deadline) {
    let failed = false;
    try {
        server.closeAllConnections();
    } catch {
        failed = true;
    }
    await bounded(new Promise((resolve, reject) => {
        server.close(error => {
            if (!error || (error.code === 'ERR_SERVER_NOT_RUNNING' && server.listening === false)) {
                resolve();
            } else {
                reject(error);
            }
        });
    }), deadline);
    if (failed) {
        throw new Error('Server cleanup failed');
    }
}
