# powr

A userspace package manager for dotfiles and system config. Written in Babashka.
Managed by [mise](https://mise.jdx.dev/).

Packages copy files to `$HOME`. No symlinks. No nix. No overlay filesystems. Files you can read are files you can trust.

---

## How it works

You organize configuration into **packages** — directories with a `package.edn` that declares what goes where. Packages live in a **repo** — any directory with a `packages.edn` registry. You register repos with powr, then `powr up` builds and deploys them.

The build pipeline for each package runs hooks in sequence:

1. **prereq** — check that required tools and conditions are present. Abort the whole run if not.
2. **prepare** — generate derived files (theme colors, compiled configs, etc.) into a tmpfs build dir.
3. **stage** — copy files into a staging area that mirrors `$HOME`.
4. **pre-install** / **post-install** — run before/after files are synced to `$HOME`.
5. **pre-uninstall** / **post-uninstall** — run before/after `powr down`.

After staging, powr installs: it diffs the staged tree against what's currently deployed, detects files it doesn't own (**foreign files**), handles files that were removed from the package (**orphans**), and syncs everything to `$HOME`.

Dependencies between packages are declared explicitly. powr resolves the full transitive closure and runs them in topological order.

---

## Install

Requires: [mise](https://mise.jdx.dev/), [babashka](https://babashka.org/)

```sh
git clone <this repo> ~/somewhere/powr
cd ~/somewhere/powr
mise run install
```

That registers the powr repo and runs `powr up powr`, which installs:
- `~/.local/bin/powr` — the wrapper script
- `~/.local/lib/powr/src/` — powr internals + the `pkg` API

---

## Quick start

```sh
# Register a repo
powr repo add ~/config --name config

# Deploy everything
powr up

# Deploy specific packages
powr up config/themes config/fish

# Tear down
powr down config/fish
```

---

## Commands

```
powr up [pkg...]           build + deploy  (no args → redeploy all currently deployed)
powr build [pkg...]        build only (stage, no deploy)
powr install [pkg...]      deploy only (no rebuild)
powr down <pkg...>         uninstall
powr diff <pkg...>         diff deployed files against $HOME
powr verify <pkg...>       check deployed files match $HOME
powr list                  list deployed packages

powr repo add <path>       register a repo  (--name to override directory name)
powr repo remove <name>    deregister
powr repo list             list registered repos

powr init-repo [path]      create packages.edn (and register the repo)
powr init-package <name>   scaffold a new package

powr test <repo>           test all packages in a repo (containerized)
```

Package names are `repo/pkg` when qualified, or bare `pkg` if unambiguous across repos.

`--force` silently overwrites foreign files and removes orphans.  
`--fail` aborts instead of prompting when foreign files or orphans are detected.

---

## Writing a package

```sh
powr init-package myapp    # creates myapp/package.edn
```

Every package has a `package.edn` — a plain EDN map declaring its name, dependencies, and files:

```clojure
;; myapp/package.edn
{:name    :myapp
 :depends [:themes]

 :files   [[:put  [:src "init.lua"]     [:stage ".config/myapp/init.lua"]]
           [:put  [:build "config.toml"] [:stage ".config/myapp/config.toml"]]
           [:put  [:src "myapp-helper"]  [:stage ".local/bin/myapp-helper"] {:mode "755"}]
           [:tree [:src "snippets"]      [:stage ".config/myapp/snippets"]]]}
```

For imperative logic — generating configs, running tools, post-install hooks — add a `build.clj` alongside `package.edn`. `pkg.fs` (as `fs`) and `pkg.core` (as `p`) are in scope automatically; no `ns` or `require` needed. A `stage` hook can also call `fs/stage-files` to add files beyond what `:files` declares — both run:

```clojure
;; myapp/build.clj

(defn prereq [ctx]
  (or (fs/which "myapp") (p/fail "myapp not found on PATH")))

(defn prepare [ctx]
  (spit (str (fs/build ctx "config.toml")) "# generated\n"))

(defn stage [ctx]
  ;; Runs after :files in package.edn — use for conditional or computed staging.
  (when (fs/which "myapp")
    (fs/stage-files ctx
      [[:put [:src "myapp-extra.conf"] [:stage ".config/myapp/extra.conf"]]])))

(defn post-install [ctx]
  (when (fs/which "myapp")
    (fs/sh "myapp" "--reload")))
```

Register it:

```clojure
;; packages.edn (at repo root)
{:myapp "myapp"}
```

Then:

```sh
powr up repo/myapp
```

---

## Context (`ctx`)

Every hook receives a `ctx` map. Use the `pkg.fs` accessors — don't reach into env vars directly.

| accessor | returns |
|---|---|
| `(fs/src ctx & parts)` | path within the package source dir |
| `(fs/build ctx & parts)` | path within the tmpfs build dir |
| `(fs/stage ctx & parts)` | path within the staging area (maps to `$HOME`) |
| `(fs/home & parts)` | path within `$HOME` |
| `fs/repo-root` | absolute path to the repo root |

For a dependency's staged output:

```clojure
(fs/staged-path ctx :themes ".config/theme.edn")
```

---

## Staging DSL

`fs/stage-files` accepts a declarative ops vector (usable in a `stage` hook, or declared directly in `package.edn` `:files`):

```clojure
[[:put  [:src "config.yaml"]          [:stage ".config/app/config.yaml"]]
 [:tree [:src "conf.d"]               [:stage ".config/fish/conf.d"]]
 [:put  [:themes/build "colors.conf"] [:stage ".config/app/colors.conf"]]
 [:put  [:src "app"]                  [:stage ".local/bin/app"] {:mode "755"}]]
```

Ops: `:put` (single file), `:tree` (recursive directory), `:glob` (pattern).  
Specifiers: `:src`, `:build`, `:stage` (own package); `:dep-name/build` (another package's build output from the same run).

---

## Cross-package build references

Packages that depend on `:themes` (or any build-heavy package) can consume its output without re-running it:

```clojure
;; package.edn — declarative
{:name    :wezterm
 :depends [:themes]
 :files   [[:put [:themes/build "wezterm.lua"] [:stage ".config/wezterm/colors.lua"]]]}
```

```clojure
;; build.clj — imperative (e.g. in prepare, to read theme data before generating)
(defn prepare [ctx]
  (let [theme (clojure.edn/read-string
                (slurp (str (fs/staged-path ctx :themes ".config/theme.edn"))))]
    ...))
```

The build root is a tmpfs path shared across the entire `powr up` invocation. Dependencies run first, so their outputs are present when consumers stage.

---

## Testing a repo

```sh
powr test myrepo
```

Runs all packages through build + install inside a container (`powr-test` image). Reports pass/fail per package.

To build the test image:

```sh
mise run test   # builds image + runs powr's own test suite
```

---

## Repo layout

```
my-repo/
  packages.edn          {:myapp "myapp"  :themes "themes"}
  myapp/
    package.edn
    build.clj           (optional — hooks only)
    config.yaml
  themes/
    package.edn
    build.clj
    src/
      ...
```

`packages.edn` is the explicit registry. Add an entry whenever you create a package directory. Paths are relative to the repo root.
