# Étape 6 — CI/CD avec GitHub Actions + GHCR

**Objectif** : à chaque `push` sur `main` :

```
┌──────────────── job "build" (x2 en parallèle : api, front) ────────────────┐
│ checkout → docker build → push sur ghcr.io  (tags : <sha du commit> + latest)│
└────────────────────────────────────────────────────────────────────────────┘
                                   │
┌──────────────── job "deploy" (environnement "production") ─────────────────┐
│ génère .env depuis les secrets → scp compose + .env sur le VPS              │
│ → ssh : docker login ghcr.io → compose pull → compose up -d → logout        │
│ → test : https://<APP_DOMAIN>/api/book répond                               │
└────────────────────────────────────────────────────────────────────────────┘
```

Choix « pro » de ce workflow :
- images taguées avec le **SHA du commit** → on sait exactement quel code tourne, rollback facile ;
- **aucun mot de passe GHCR stocké sur le VPS** : le login utilise le `GITHUB_TOKEN` éphémère du job ;
- secrets dans un **Environment GitHub** `production` (protégeable par une validation manuelle) ;
- un utilisateur `deploy` dédié, avec sa propre clé SSH ;
- cache Docker entre les builds → builds suivants beaucoup plus rapides ;
- un seul déploiement à la fois (`concurrency`).

---

## 6.1 Utilisateur `deploy` sur le VPS

GitHub Actions ne reçoit **pas** ton compte `seb` (qui a `sudo`) mais un compte dédié :

| | `seb` (toi) | `deploy` (GitHub Actions) |
|---|---|---|
| `sudo` | oui | **non** |
| mot de passe | oui | **aucun** (clé uniquement) |
| Docker | oui | oui (son seul rôle) |
| écrit dans | partout via sudo | `/opt/apps/demo-books` |

> ⚠️ Être dans le groupe `docker` revient presque à être root (on peut lancer un conteneur qui
> monte `/`). Le compte reste sensible ; l'intérêt est de séparer les rôles et de pouvoir révoquer
> GitHub sans toucher à ton accès.

Connecté avec `ssh vps` :

```bash
sudo adduser --disabled-password --gecos "" deploy
sudo usermod -aG docker deploy
sudo mkdir -p /opt/apps/demo-books
sudo chown deploy:deploy /opt/apps/demo-books
```

Vérifie :

```bash
groups deploy
ls -ld /opt/apps/demo-books
sudo -u deploy docker ps
```

Attendu : `deploy : deploy users docker` (`users` est ajouté par défaut sur Debian 12), le dossier
appartient à `deploy deploy`, et `docker ps` liste `traefik` et `portainer`.

## 6.2 Clé SSH dédiée au déploiement (sur ton PC)

**Sans passphrase** (GitHub Actions ne peut pas en taper une) — c'est pour ça qu'elle est dédiée et
séparée de ta clé perso :

```powershell
ssh-keygen -t ed25519 -C "github-actions-deploy" -f "$env:USERPROFILE/.ssh/deploy_demo"
```

Appuie **deux fois sur Entrée** quand la passphrase est demandée.

Envoie la clé publique sur le VPS — **depuis PowerShell sur ton PC**, pas dans la session SSH :

```powershell
scp "$env:USERPROFILE/.ssh/deploy_demo.pub" vps:/tmp/deploy_demo.pub
```

Tu dois voir une ligne `deploy_demo.pub  100% ...`. On passe par `/tmp` car `seb` ne peut pas écrire
chez `deploy`.

Puis, connecté au VPS avec `ssh vps`, installe-la pour `deploy` (`install` crée/copie avec le bon
propriétaire et les bons droits en une commande — SSH refuse une clé aux droits trop ouverts) :

```bash
sudo install -d -m 700 -o deploy -g deploy /home/deploy/.ssh
sudo install -m 600 -o deploy -g deploy /tmp/deploy_demo.pub /home/deploy/.ssh/authorized_keys
rm /tmp/deploy_demo.pub
```

> `install: impossible d'évaluer '/tmp/deploy_demo.pub'` → le `scp` n'a pas été fait (ou a été tapé
> dans la session SSH au lieu de PowerShell sur le PC).

Teste depuis ton PC :

```powershell
ssh -i "$env:USERPROFILE/.ssh/deploy_demo" -o IdentitiesOnly=yes deploy@vps "whoami; docker ps --format '{{.Names}}'"
```

- `deploy@vps` : l'alias `vps` fournit l'adresse, mais on remplace l'utilisateur ;
- `IdentitiesOnly=yes` : n'essaie **que** cette clé (sinon SSH présente d'abord ta clé perso, refusée,
  et avec `MaxAuthTries 3` on se fait vite bloquer).

Attendu : `deploy`, puis `portainer` et `traefik`, sans aucun mot de passe.

## 6.3 Empreinte du VPS et mot de passe PostgreSQL

### Ligne `SSH_KNOWN_HOSTS`

GitHub Actions doit vérifier qu'il parle **au bon serveur** (anti « man in the middle ») : c'est le
« Are you sure you want to continue connecting (yes/no)? », mais répondu à l'avance.

> ⚠️ `ssh-keyscan` de Windows (OpenSSH 9.5) échoue avec
> `choose_kex: unsupported KEX method sntrup761x25519-sha512@openssh.com` : c'est un bug de l'outil
> Windows, pas du serveur. On lit donc la clé **à la source, sur le VPS**.

Connecté avec `ssh vps` :

```bash
echo "<ip-vps> $(cut -d' ' -f1,2 /etc/ssh/ssh_host_ed25519_key.pub)"
```

La ligne affichée (`<ip-vps> ssh-ed25519 AAAA...`) est la valeur de `SSH_KNOWN_HOSTS`.

Contrôle croisé (optionnel) : l'empreinte vue par le serveur…

```bash
ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub
```

… doit être la même que celle enregistrée par ton PC lors de ta première connexion :

```powershell
ssh-keygen -lF <ip-vps> -f "$env:USERPROFILE/.ssh/known_hosts"
```

(même `SHA256:...` sur la ligne `ED25519`).

### Mot de passe PostgreSQL de prod

**Différent** du local, aléatoire, **alphanumérique** (les `$`, `'`, `"` posent des soucis dans les
`.env`). Dans PowerShell sur ton PC, avec le générateur **cryptographique** (pas `Get-Random`) :

```powershell
$b = New-Object byte[] 24; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); [Convert]::ToBase64String($b) -replace '[+/=]', ''
```

Range-le dans ton gestionnaire de mots de passe. Il n'ira **que** dans le secret GitHub
`POSTGRES_PASSWORD` — jamais dans le projet.

## 6.4 Environment et secrets GitHub

Repo GitHub → **Settings** → **Environments** → **New environment** → `production`.

Dans cet environnement, ajoute :

**Environment secrets**

| Nom | Valeur |
|---|---|
| `SSH_HOST` | `<ip-vps>` |
| `SSH_USER` | `deploy` |
| `SSH_PRIVATE_KEY` | contenu **complet** de `deploy_demo` (sans `.pub`), y compris les lignes `-----BEGIN…` / `-----END…` |
| `SSH_KNOWN_HOSTS` | la ligne `<ip-vps> ssh-ed25519 AAAA...` obtenue en 6.3 |
| `POSTGRES_USER` | ex. `demo` |
| `POSTGRES_PASSWORD` | le mot de passe généré en 6.3 |

Pour copier la clé privée sans la retaper :

```powershell
Get-Content "$env:USERPROFILE/.ssh/deploy_demo" -Raw | Set-Clipboard
```

puis Ctrl+V dans le champ GitHub. Une fois enregistrés, GitHub ne réaffiche **jamais** un secret :
on peut seulement le remplacer.

**Environment variables** (non secrètes, visibles dans les logs)

| Nom | Valeur |
|---|---|
| `APP_DOMAIN` | `demo.<domaine>` |
| `POSTGRES_DB` | `demo-books` |

> 💡 Option démo : dans l'environnement, coche **Required reviewers** et mets-toi. Chaque déploiement
> attendra ton clic « Approve » dans l'onglet Actions. Très parlant pour les stagiaires.
> (Gratuit sur un repo **public** ; sur un repo privé il faut un plan payant.)

Vérifie aussi : **Settings → Actions → General → Workflow permissions** → laisse
« Read repository contents and packages permissions » (le workflow demande lui-même `packages: write`).

## 6.5 Le workflow

Crée `.github/workflows/deploy.yml` à la racine du repo :

```yaml
name: Build & Deploy

on:
  push:
    branches: [main]
  workflow_dispatch:            # bouton "Run workflow" pour relancer à la main

concurrency:
  group: production
  cancel-in-progress: false     # ne jamais interrompre un déploiement en cours

jobs:
  build:
    name: Build ${{ matrix.service }}
    runs-on: ubuntu-latest
    permissions:
      contents: read
      packages: write
    strategy:
      matrix:
        include:
          - service: api
            context: ./bend
          - service: front
            context: ./fend
    steps:
      - uses: actions/checkout@v6

      # GHCR exige des noms en minuscules (ByaSebastien → byasebastien)
      - name: Nom de l'image
        run: echo "IMAGE=ghcr.io/${GITHUB_REPOSITORY,,}/${{ matrix.service }}" >> "$GITHUB_ENV"

      - uses: docker/setup-buildx-action@v4

      - uses: docker/login-action@v4
        with:
          registry: ghcr.io
          username: ${{ github.actor }}
          password: ${{ secrets.GITHUB_TOKEN }}

      - uses: docker/build-push-action@v7
        with:
          context: ${{ matrix.context }}
          push: true
          tags: |
            ${{ env.IMAGE }}:${{ github.sha }}
            ${{ env.IMAGE }}:latest
          cache-from: type=gha,scope=${{ matrix.service }}
          cache-to: type=gha,mode=max,scope=${{ matrix.service }}

  deploy:
    name: Deploy production
    needs: build
    runs-on: ubuntu-latest
    environment:
      name: production
      url: https://${{ vars.APP_DOMAIN }}
    permissions:
      contents: read
      packages: read
    env:
      SSH_HOST: ${{ secrets.SSH_HOST }}
      SSH_USER: ${{ secrets.SSH_USER }}
      APP_DIR: /opt/apps/demo-books
    steps:
      - uses: actions/checkout@v6

      - name: Configurer SSH
        env:
          SSH_PRIVATE_KEY: ${{ secrets.SSH_PRIVATE_KEY }}
          SSH_KNOWN_HOSTS: ${{ secrets.SSH_KNOWN_HOSTS }}
        run: |
          install -m 700 -d ~/.ssh
          printf '%s\n' "$SSH_PRIVATE_KEY" > ~/.ssh/id_ed25519
          chmod 600 ~/.ssh/id_ed25519
          printf '%s\n' "$SSH_KNOWN_HOSTS" > ~/.ssh/known_hosts

      # Les secrets passent par des variables d'environnement (jamais ${{ }} dans un script)
      - name: Générer le .env de production
        env:
          APP_DOMAIN: ${{ vars.APP_DOMAIN }}
          POSTGRES_DB: ${{ vars.POSTGRES_DB }}
          POSTGRES_USER: ${{ secrets.POSTGRES_USER }}
          POSTGRES_PASSWORD: ${{ secrets.POSTGRES_PASSWORD }}
        run: |
          {
            echo "APP_DOMAIN=${APP_DOMAIN}"
            echo "POSTGRES_DB=${POSTGRES_DB}"
            echo "POSTGRES_USER=${POSTGRES_USER}"
            echo "POSTGRES_PASSWORD=${POSTGRES_PASSWORD}"
            echo "IMAGE_PREFIX=ghcr.io/${GITHUB_REPOSITORY,,}"
            echo "IMAGE_TAG=${GITHUB_SHA}"
          } > .env.prod

      - name: Copier les fichiers sur le VPS
        run: |
          scp docker-compose.prod.yml "${SSH_USER}@${SSH_HOST}:${APP_DIR}/docker-compose.yml"
          scp .env.prod "${SSH_USER}@${SSH_HOST}:${APP_DIR}/.env"

      - name: Déployer
        env:
          GHCR_USER: ${{ github.actor }}
          GHCR_TOKEN: ${{ secrets.GITHUB_TOKEN }}
        run: |
          ssh "${SSH_USER}@${SSH_HOST}" bash -s <<EOF
            set -euo pipefail
            cd "${APP_DIR}"
            chmod 600 .env
            echo "${GHCR_TOKEN}" | docker login ghcr.io -u "${GHCR_USER}" --password-stdin
            docker compose pull
            docker compose up -d --remove-orphans
            docker logout ghcr.io
            docker image prune -f
          EOF

      - name: Vérifier que l'appli répond
        env:
          APP_DOMAIN: ${{ vars.APP_DOMAIN }}
        run: |
          for i in $(seq 1 24); do
            if curl -fsS "https://${APP_DOMAIN}/api/book" > /dev/null; then
              echo "✅ L'API répond"; exit 0
            fi
            echo "En attente du démarrage... ($i/24)"; sleep 5
          done
          echo "❌ L'API ne répond pas après 2 minutes"; exit 1
```

> Versions vérifiées en décembre 2026 (`checkout@v6`, `setup-buildx@v4`, `login@v4`,
> `build-push@v7`) : vérifie qu'il n'existe pas une version majeure plus récente sur leur page
> GitHub au moment où tu mets en place.
>
> ⚠️ YAML : l'indentation compte, **espaces uniquement**, jamais de tabulations.

### Ce que fait chaque partie (pour expliquer aux stagiaires)

| Partie | Explication |
|---|---|
| `matrix` | Le même job tourne deux fois en parallèle, une fois par service |
| `permissions: packages: write` | Le `GITHUB_TOKEN` du job peut publier sur GHCR — rien d'autre |
| `cache-from/to: type=gha` | Les couches Docker (dépendances Maven/npm) sont réutilisées d'un build à l'autre |
| `needs: build` | Le déploiement n'a lieu que si les **deux** images sont construites |
| `environment: production` | Donne accès aux secrets de l'environnement + historique des déploiements |
| `known_hosts` | Empêche une attaque « man in the middle » : GitHub vérifie l'identité du VPS |
| `docker login` … `logout` | Le token GitHub n'est valable que le temps du job : rien de durable sur le VPS |
| `IMAGE_TAG=<sha>` dans `.env` | Le VPS sait quelle version exacte tourne ; un `docker compose up -d` manuel reste cohérent |
| Dernière étape `curl` | Le workflow échoue (rouge) si l'appli ne répond pas après le déploiement |

## 6.6 Pousser

```powershell
git add .github/workflows/deploy.yml
```

```powershell
git commit -m "ci: build et déploiement automatique"
```

```powershell
git push
```

**Ce push déclenche le premier vrai déploiement.** Suis-le dans l'onglet **Actions** du repo :

- `Build api` et `Build front` en parallèle (3–5 min la première fois, sans cache) ;
- puis `Deploy production` (si la validation manuelle est activée : **Review deployments** →
  **Approve and deploy**) ;
- au premier accès à `demo.<domaine>`, Traefik demande le certificat à Let's Encrypt : les premières
  tentatives du `curl` peuvent échouer quelques secondes, il réessaie pendant 2 minutes.

Tout vert → ouvre `https://demo.<domaine>`. 🎉

Vérification depuis l'extérieur (Git Bash, WSL ou le VPS) :

```bash
curl -s https://demo.<domaine>/api/book          # JSON des livres
curl -sI http://demo.<domaine>/ | head -2        # 308 Permanent Redirect vers https
```

Le certificat est émis par **Let's Encrypt** et valable 90 jours, renouvelé automatiquement par Traefik.

## ✅ Checklist

- [ ] Utilisateur `deploy` créé, dans le groupe `docker`, propriétaire de `/opt/apps/demo-books`
- [ ] Clé SSH dédiée testée
- [ ] Environment `production` avec 6 secrets et 2 variables
- [ ] Workflow commité et poussé
- [ ] Les deux jobs passent au vert

## 🔜 Pour aller plus loin (bonus démo)

- **Tests avant build** : un job `test` avec `mvn -B verify` (+ un conteneur `services: postgres`,
  car `BendApplicationTests` charge le contexte Spring donc a besoin d'une base) et `npm ci && npm run build`
  pour le front. Ajoute `needs: test` au job `build`.
- **Pull requests** : lancer uniquement les tests sur `pull_request`, et déployer seulement sur `main`.
- **Protection de branche** : interdire le push direct sur `main`, imposer une PR + CI verte.
- **Scan de sécurité** des images avec Trivy (`aquasecurity/trivy-action`).
- **Dependabot** pour les mises à jour des dépendances Maven, npm, Docker et Actions.
