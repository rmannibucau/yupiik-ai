/* Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0.
 */

export const browserQualificationLimits = Object.freeze([
  'Headless Linux Firefox only; not whole A-F/native/platform qualification',
  'Checks not listed as PASS remain unverified when an earlier check fails',
  'When reached, raw defense challenge is BiDi injection into production iframe, distinct from sanitized publication',
  'Controlled clocks/timers; not real-time scheduler latency qualification',
  'Web API persistence checks and reload; not forensic disk/OS swap or external saved-copy erasure',
]);

/** One report, after cleanup settles. This does not attest external containment. */
export function browserQualificationFinalizer({ snapshot, cleanup, writeResult }) {
  let completion;
  return () => {
    completion ??= (async () => {
      let cleanupResult;
      try {
        cleanupResult = await cleanup();
      } catch {
        cleanupResult = { status: 'failed', failures: ['cleanup'] };
      }
      const state = snapshot();
      const functionality = state.functionalPassed === true && state.timedOut !== true ? 'passed' : 'failed';
      const cleanupPassed = cleanupResult?.status === 'passed'
        && Array.isArray(cleanupResult.failures) && cleanupResult.failures.length === 0;
      const result = {
        schema: 2,
        status: functionality === 'passed' && cleanupPassed ? 'passed' : 'failed',
        functionality,
        cleanup: {
          status: cleanupPassed ? 'passed' : 'failed',
          failures: cleanupPassed ? [] : Array.isArray(cleanupResult?.failures) && cleanupResult.failures.length > 0
            ? cleanupResult.failures.filter(value => [
              'websocket', 'browser-process', 'http-server', 'profile', 'input',
            ].includes(value)) : ['cleanup'],
        },
        containment: 'not-attested-by-browser-harness',
        browser: state.browser,
        checks: [...state.checks],
        failure: functionality === 'passed' ? null : 'browser-checks-incomplete',
        limits: [...browserQualificationLimits],
      };
      if (result.cleanup.status === 'failed' && result.cleanup.failures.length === 0) {
        result.cleanup.failures.push('cleanup');
      }
      await writeResult(result);
      return result;
    })();
    return completion;
  };
}
