# Shared frontend toolchain

`node-setup` is a setup-only POM module.
It runs `frontend-maven-plugin:install-node-and-npm` during `generate-resources`.
There is no Java setup program, exec execution, or nested Maven invocation.

The root POM manages the plugin version, Node/npm versions, shared installation directory, skip flag, and npm install arguments.
The installation is under the checkout's `.frontend/` directory, outside module `target` directories.
All three modules use that same installation through the inherited frontend plugin configuration.
Module-relative checkout-root properties also support nested Maven `-f` invocations.
An absolute `-Dfrontend.install.directory=/path/to/shared/toolchain` can select another shared location.

Web and Bestie declare optional, provided POM dependencies on `node-setup`.
These dependencies order the setup module before the consumers, including parallel reactor builds, without adding a runtime or shaded dependency.
The consumers execute only npm install (or npm ci), npm run build, and their npm tests.
They do not install Node/npm themselves.
The presence of `CI`, including `CI=false`, selects `npm ci`; otherwise the default is `npm install`.

For example, from the repository root:

```bash
mvn -pl coding-agent/web,coding-agent/extensions/bestie -am verify
```

Include `-am` when selecting consumers so that the setup module participates in the reactor.
For backend-only/offline verification:

```bash
mvn -o -pl coding-agent/web,coding-agent/extensions/bestie -am -Dskip.frontend=true verify
```

`skip.frontend=true` skips both the setup plugin goal and consumer npm executions.
Without that skip flag, the frontend plugin owns provisioning and may need network access for a missing toolchain or dependencies.
The installation survives `mvn clean` because it is outside `target`.
The reactor dependency orders setup within one build; no custom cross-process locking or atomic publication protocol is provided.

`documentation`'s `FrontendToolchainTest` checks the setup goal, npm-only consumers, shared configuration, dependency ordering and CI selection contract.
Effective-POM and skipped-lifecycle checks can run offline without installing Node or running npm.
Cold provisioning and Windows execution require separate qualification.
