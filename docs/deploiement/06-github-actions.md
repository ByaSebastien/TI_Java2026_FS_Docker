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

```bash
sudo adduser --disabled-password --gecos "" deploy
sudo usermod -aG docker deploy
sudo mkdir -p /opt/apps/demo-books
sudo chown -R deploy:deploy /opt/apps/demo-books
```

## 6.2 Clé SSH dédiée au déploiement (sur ton PC)

**Sans passphrase** (GitHub Actions ne peut pas en taper une) — c'est pour ça qu'elle est dédiée :

```powershell
ssh-keygen -t ed25519 -C "github-actions-deploy" -f "$env:USERPROFILE/.ssh/deploy_demo" -N '""'
```

> Si `-N '""'` pose problème dans ta version de PowerShell, lance la commande sans `-N`
> et appuie deux fois sur Entrée quand la passphrase est demandée.

Envoie la clé publique sur le VPS :

```powershell
scp "$env:USERPROFILE/.ssh/deploy_demo.pub" vps:/tmp/deploy_demo.pub
```

Puis, connecté au VPS avec `ssh vps`, installe-la pour `deploy` :

```bash
sudo install -d -m 700 -o deploy -g deploy /home/deploy/.ssh
sudo install -m 600 -o deploy -g deploy /tmp/deploy_demo.pub /home/deploy/.ssh/authorized_keys
rm /tmp/deploy_demo.pub
```

Teste :

```powershell
ssh -i "$env:USERPROFILE/.ssh/deploy_demo" deploy@<ip-vps> "docker ps"
```

Récupère l'empreinte du serveur (pour que GitHub Actions vérifie qu'il parle au bon serveur) :

```powershell
ssh-keyscan -t ed25519 <ip-vps>
```

Garde la ligne affichée (elle commence par l'IP) pour le secret `SSH_KNOWN_HOSTS`.

## 6.3 Mot de passe PostgreSQL de prod

Génère-le **alphanumérique** (évite les `$`, `'`, `"` qui posent des soucis dans les `.env`) :

```powershell
-join ((48..57) + (65..90) + (97..122) | Get-Random -Count 32 | ForEach-Object { [char]$_ })
```

## 6.4 Environment et secrets GitHub

Repo GitHub → **Settings** → **Environments** → **New environment** → `production`.

Dans cet environnement, ajoute :

**Environment secrets**

| Nom | Valeur |
|---|---|
| `SSH_HOST` | `<ip-vps>` |
| `SSH_USER` | `deploy` |
| `SSH_PRIVATE_KEY` | contenu **complet** de `C:\Users\<toi>\.ssh\deploy_demo` (y compris les lignes `-----BEGIN…` / `-----END…`) |
| `SSH_KNOWN_HOSTS` | la ligne obtenue avec `ssh-keyscan` |
| `POSTGRES_USER` | ex. `demo` |
| `POSTGRES_PASSWORD` | le mot de passe généré en 6.3 |

**Environment variables** (non secrètes)

| Nom | Valeur |
|---|---|
| `APP_DOMAIN` | `demo.<domaine>` |
| `POSTGRES_DB` | `demo-books` |

> 💡 Option démo : dans l'environnement, coche **Required reviewers** et mets-toi. Chaque déploiement
> attendra ton clic « Approve » dans l'onglet Actions. Très parlant pour les stagiaires.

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
      - uses: actions/checkout@v5

      # GHCR exige des noms en minuscules (ByaSebastien → byasebastien)
      - name: Nom de l'image
        run: echo "IMAGE=ghcr.io/${GITHUB_REPOSITORY,,}/${{ matrix.service }}" >> "$GITHUB_ENV"

      - uses: docker/setup-buildx-action@v3

      - uses: docker/login-action@v3
        with:
          registry: ghcr.io
          username: ${{ github.actor }}
          password: ${{ secrets.GITHUB_TOKEN }}

      - uses: docker/build-push-action@v6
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
      - uses: actions/checkout@v5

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

> Les numéros de version des actions (`@v5`, `@v3`, `@v6`) : vérifie qu'il n'existe pas une
> version majeure plus récente sur leur page GitHub au moment où tu mets en place.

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

Suis l'exécution dans l'onglet **Actions** du repo.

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
