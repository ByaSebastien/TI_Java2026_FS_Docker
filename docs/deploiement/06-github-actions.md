# Étape 6 — CI/CD avec GitHub Actions + GHCR

**Objectif** : à chaque `push` sur `main`, GitHub construit les images Docker de l'appli, les publie
sur le registre GitHub (GHCR), puis les déploie sur le VPS, sans aucune action manuelle.

**Pourquoi** : jusqu'ici, mettre une nouvelle version en ligne voudrait dire se connecter au VPS,
récupérer le code, builder, relancer… à la main, avec le risque d'oublier une étape. Avec une chaîne
**CI/CD** (*Continuous Integration / Continuous Deployment*), le déploiement devient une conséquence
automatique, reproductible et tracée d'un `git push`.

```
 ton PC                GitHub                                         VPS
┌────────┐  git push  ┌──────────────── job "build" (x2 en parallèle : api, front) ────────────────┐
│  code  │ ─────────► │ checkout → docker build → push sur ghcr.io  (tags : <sha du commit> + latest)│
└────────┘            └────────────────────────────────────────────────────────────────────────────┘
                                                   │ (seulement si les deux builds réussissent)
                      ┌──────────────── job "deploy" (environnement "production") ─────────────────┐
                      │ génère .env depuis les secrets → scp compose + .env sur le VPS              │
                      │ → ssh : docker login ghcr.io → compose pull → compose up -d → logout        │
                      │ → test : https://<APP_DOMAIN>/api/book répond                               │
                      └────────────────────────────────────────────────────────────────────────────┘
                                                   │ ssh (utilisateur deploy)
                                                   ▼
                                    /opt/apps/demo-books : docker compose
                                    (images tirées depuis ghcr.io)
```

Les choix « pro » de ce workflow, que tu retrouveras expliqués étape par étape :

| Choix | Ce que ça apporte |
|---|---|
| Images taguées avec le **SHA du commit** | On sait exactement quel code tourne ; revenir en arrière = redéployer un ancien tag |
| **Aucun mot de passe GHCR stocké sur le VPS** | Le login utilise le `GITHUB_TOKEN` éphémère du job, qui expire à la fin |
| Secrets dans un **Environment GitHub** `production` | Secrets isolés, historique des déploiements, validation manuelle possible |
| Utilisateur **`deploy`** dédié avec sa propre clé SSH | GitHub n'a jamais ton compte admin ; accès révocable à tout moment |
| **Cache Docker** entre les builds | Les builds suivants passent de plusieurs minutes à quelques dizaines de secondes |
| **Un seul déploiement à la fois** (`concurrency`) | Deux pushs rapprochés ne se marchent pas dessus |

---

## 6.1 Utilisateur `deploy` sur le VPS

**Objectif** : créer un compte Linux réservé aux déploiements automatiques.

**Pourquoi** : c'est le principe de **séparation des rôles**. GitHub Actions ne reçoit **pas** ton
compte `seb` (qui a `sudo`) mais un compte qui ne sait faire qu'une chose : piloter Docker dans un
dossier précis.

| | `seb` (toi) | `deploy` (GitHub Actions) |
|---|---|---|
| `sudo` | oui | **non** |
| mot de passe | oui | **aucun** (clé uniquement) |
| Docker | oui | oui (son seul rôle) |
| écrit dans | partout via sudo | `/opt/apps/demo-books` |

> ⚠️ Être dans le groupe `docker` revient presque à être root : on peut lancer un conteneur qui monte
> `/` et y modifier n'importe quel fichier. Le compte `deploy` reste donc **sensible**. Son intérêt
> n'est pas d'être inoffensif, mais d'être **séparé** : il a sa propre clé, dédiée à GitHub, que tu
> peux révoquer à tout moment sans toucher à ton propre accès.

**Commandes** — connecté au VPS (`ssh vps`) :

```bash
sudo adduser --disabled-password --gecos "" deploy
```

```bash
sudo usermod -aG docker deploy
```

```bash
sudo mkdir -p /opt/apps/demo-books
```

```bash
sudo chown deploy:deploy /opt/apps/demo-books
```

**Explication**

| Élément | Rôle |
|---|---|
| `adduser … deploy` | Crée l'utilisateur `deploy` et son dossier `/home/deploy` |
| `--disabled-password` | Aucun mot de passe : impossible de se connecter autrement qu'avec une clé SSH autorisée |
| `--gecos ""` | Laisse vides les infos « nom complet, téléphone… » pour que la commande ne pose pas de questions |
| `usermod -aG docker deploy` | Ajoute (`-a`, *append*) `deploy` au groupe (`-G`) `docker` : il peut utiliser Docker sans `sudo` |
| `mkdir -p /opt/apps/demo-books` | Crée le dossier de l'appli (`-p` crée aussi `/opt/apps` au passage). `/opt` est l'emplacement standard des applis ajoutées à la main |
| `chown deploy:deploy …` | Donne le dossier à `deploy` (utilisateur:groupe) : c'est là, et seulement là, qu'il déposera `docker-compose.yml` et `.env` |

> 💡 On ne lance **pas** `usermod -aG sudo deploy` : c'est volontaire. Sans `sudo`, `deploy` ne peut ni
> installer de paquet, ni changer la config SSH, ni toucher au pare-feu.

**Vérification**

```bash
groups deploy
```

```bash
ls -ld /opt/apps/demo-books
```

```bash
sudo -u deploy docker ps
```

`sudo -u deploy` exécute la commande **en tant que** `deploy` : c'est le meilleur moyen de vérifier
que ce compte a bien accès à Docker.

**Résultat attendu**

- `deploy : deploy users docker` (`users` est ajouté par défaut sur Debian 12) ;
- le dossier appartient à `deploy deploy` ;
- `docker ps` liste `traefik` et `portainer`.

## 6.2 Clé SSH dédiée au déploiement

**Objectif** : donner à GitHub Actions une clé SSH qui ouvre **uniquement** le compte `deploy`.

**Pourquoi** :

- GitHub Actions est un robot : il ne peut pas taper de passphrase. La clé est donc **sans
  passphrase** ;
- une clé sans passphrase ne doit jamais être ta clé personnelle : on en crée une **dédiée**, qui ne
  sert qu'à ça. Si elle fuit, on la supprime du VPS et on en génère une autre, sans conséquence sur
  ton accès admin.

```
   ton PC                                         VPS
┌──────────────────────────┐                ┌──────────────────────────────────────┐
│ deploy_demo     (privée) │ ── secret ──►  │                                      │
│        └─► GitHub (6.4)  │   GitHub       │ /home/deploy/.ssh/authorized_keys    │
│ deploy_demo.pub (publique)── scp + install ─►  (contient deploy_demo.pub)        │
└──────────────────────────┘                └──────────────────────────────────────┘
```

### Générer la clé

**Commande** — dans PowerShell sur ton PC :

```powershell
ssh-keygen -t ed25519 -C "github-actions-deploy" -f "$env:USERPROFILE/.ssh/deploy_demo"
```

| Élément | Rôle |
|---|---|
| `-t ed25519` | Algorithme moderne, clé courte et très sûre |
| `-C "github-actions-deploy"` | Commentaire ajouté à la clé publique : permet de la reconnaître dans `authorized_keys` |
| `-f "…/deploy_demo"` | Nom du fichier : crée `deploy_demo` (privée) et `deploy_demo.pub` (publique). Le chemin est entre guillemets avec des slashs, convention de ce guide pour PowerShell |

Quand la passphrase est demandée, appuie **deux fois sur Entrée** (passphrase vide).

### Envoyer la clé publique sur le VPS

**Pourquoi en deux temps** : ton compte `seb` n'a pas le droit d'écrire dans `/home/deploy`. On
dépose donc d'abord le fichier dans `/tmp` (accessible à tous), puis on l'installe chez `deploy` avec
`sudo`.

**Commande** — dans PowerShell **sur ton PC** (`scp` copie *depuis* ta machine *vers* le VPS) :

```powershell
scp "$env:USERPROFILE/.ssh/deploy_demo.pub" vps:/tmp/deploy_demo.pub
```

`vps:` réutilise l'alias défini dans ton `~/.ssh/config` (étape [02](02-securiser-vps.md)) : même
hôte, même utilisateur, même clé que `ssh vps`.

**Résultat attendu** : une ligne `deploy_demo.pub  100% ...`.

### Installer la clé pour `deploy`

**Commandes** — connecté au VPS (`ssh vps`) :

```bash
sudo install -d -m 700 -o deploy -g deploy /home/deploy/.ssh
```

```bash
sudo install -m 600 -o deploy -g deploy /tmp/deploy_demo.pub /home/deploy/.ssh/authorized_keys
```

```bash
rm /tmp/deploy_demo.pub
```

**Explication** : `install` fait en **une seule commande** ce qui demanderait sinon `mkdir`/`cp` +
`chown` + `chmod`.

| Élément | Rôle |
|---|---|
| `install -d` | Crée un **dossier** (*directory*) |
| `install` (sans `-d`) | Copie un **fichier** vers sa destination |
| `-m 700` / `-m 600` | Droits (*mode*) : `700` = seul le propriétaire entre dans le dossier ; `600` = seul le propriétaire lit/écrit le fichier |
| `-o deploy -g deploy` | Propriétaire (*owner*) et groupe : `deploy` |
| `authorized_keys` | Liste des clés publiques autorisées à se connecter à ce compte |
| `rm /tmp/…` | On fait le ménage : la copie temporaire n'a plus d'utilité |

> 🎓 Pour les stagiaires : SSH est volontairement strict. Il **ignore** un `authorized_keys` que
> d'autres utilisateurs pourraient modifier (sinon n'importe qui pourrait y ajouter sa clé). D'où les
> droits `700` sur `.ssh` et `600` sur le fichier, appartenant à `deploy`.

### Tester la connexion

**Commande** — dans PowerShell sur ton PC :

```powershell
ssh -i "$env:USERPROFILE/.ssh/deploy_demo" -o IdentitiesOnly=yes deploy@vps "whoami; docker ps --format '{{.Names}}'"
```

| Élément | Rôle |
|---|---|
| `-i "…/deploy_demo"` | Utilise la clé privée de déploiement |
| `-o IdentitiesOnly=yes` | Présente **uniquement** cette clé. Par défaut SSH propose aussi tes autres clés ; ici on veut tester exactement ce que fera GitHub, et rester bien sous la limite `MaxAuthTries 3` de l'étape 2 |
| `deploy@vps` | L'alias `vps` fournit l'hôte, le `deploy@` remplace l'utilisateur de l'alias |
| `"whoami; docker ps …"` | Commandes exécutées à distance, puis la connexion se ferme. `--format '{{.Names}}'` n'affiche que les noms des conteneurs |

**Résultat attendu** : `deploy`, puis `portainer` et `traefik`, sans aucun mot de passe demandé.
C'est la preuve que la clé ouvre le bon compte et que ce compte pilote Docker.

## 6.3 Empreinte du VPS et mot de passe PostgreSQL

### Ligne `SSH_KNOWN_HOSTS`

**Objectif** : fournir à GitHub Actions l'identité du VPS, pour qu'il vérifie qu'il parle **au bon
serveur**.

**Pourquoi** : en SSH, ce n'est pas seulement toi qui prouves ton identité au serveur ; le serveur
prouve aussi la sienne grâce à sa **clé d'hôte**. Lors de ta première connexion, SSH t'a demandé
« Are you sure you want to continue connecting (yes/no)? » puis a enregistré cette clé dans ton
fichier `known_hosts`. Aux connexions suivantes, il compare : si la clé change, il refuse.

Cette protection bloque l'attaque **man-in-the-middle** : quelqu'un qui intercepterait le trafic et se
ferait passer pour ton VPS ne possède pas sa clé d'hôte privée, la vérification échoue, et GitHub
n'envoie ni fichier ni secret.

```
  GitHub Actions                    ?                     VPS
  known_hosts : <ip-vps> ssh-ed25519 AAAA…   ◄── compare ──  clé d'hôte présentée
  identique → connexion   /   différente → refus immédiat
```

GitHub Actions ne peut pas répondre « yes » à la question : on lui donne donc la réponse **à
l'avance**, sous forme d'une ligne `known_hosts`.

**Méthode** : on lit la clé d'hôte **directement sur le VPS**. C'est la source la plus fiable : tu la
lis sur le serveur lui-même, à travers ta connexion `ssh vps` déjà vérifiée.

**Commande** — connecté au VPS (`ssh vps`) :

```bash
echo "<ip-vps> $(cut -d' ' -f1,2 /etc/ssh/ssh_host_ed25519_key.pub)"
```

| Élément | Rôle |
|---|---|
| `/etc/ssh/ssh_host_ed25519_key.pub` | Clé d'hôte **publique** du serveur (format : `type clé commentaire`) |
| `cut -d' ' -f1,2` | Découpe sur les espaces (`-d' '`) et garde les champs 1 et 2 : `ssh-ed25519 AAAA…` (sans le commentaire) |
| `$( … )` | Insère le résultat de la commande dans le texte |
| `echo "<ip-vps> …"` | Préfixe avec l'adresse du serveur : c'est le format d'une ligne `known_hosts` (`hôte type clé`) |

**Résultat attendu** : une ligne `<ip-vps> ssh-ed25519 AAAA...`. C'est la valeur du secret
`SSH_KNOWN_HOSTS`.

**Contrôle croisé (bonne pratique)** : on compare l'**empreinte** (résumé court de la clé) vue par le
serveur avec celle que ton PC a enregistrée lors de ta première connexion.

Connecté au VPS (`ssh vps`) :

```bash
ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub
```

Dans PowerShell sur ton PC :

```powershell
ssh-keygen -lF <ip-vps> -f "$env:USERPROFILE/.ssh/known_hosts"
```

| Élément | Rôle |
|---|---|
| `ssh-keygen -l` | Affiche l'empreinte (*fingerprint*) d'une clé |
| `-f <fichier>` | Fichier à lire |
| `-F <ip-vps>` | Cherche (*find*) cet hôte dans un fichier `known_hosts` |

**Résultat attendu** : le même `SHA256:...` des deux côtés, sur la ligne `ED25519`. Les deux sources
indépendantes concordent : la ligne que tu vas confier à GitHub est la bonne.

### Mot de passe PostgreSQL de prod

**Objectif** : générer un mot de passe fort, propre à la production.

**Pourquoi** :

- **différent** du local : le mot de passe de dev est dans `.env` sur ton PC, celui de prod ne doit
  exister que dans GitHub ;
- **aléatoire** et long : personne ne peut le deviner ;
- **alphanumérique** : il va être écrit dans un fichier `.env` puis lu par Docker Compose. Les
  caractères `$`, `'`, `"` y ont une signification spéciale (variables, guillemets) ; avec seulement
  des lettres et des chiffres, la valeur est lue telle quelle partout ;
- généré par un **générateur cryptographique** : `Get-Random` produit des nombres
  *pseudo-aléatoires* prévisibles, faits pour des jeux ou des tests, pas pour des secrets.

**Commande** — dans PowerShell sur ton PC :

```powershell
$b = New-Object byte[] 24; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); [Convert]::ToBase64String($b) -replace '[+/=]', ''
```

| Élément | Rôle |
|---|---|
| `New-Object byte[] 24` | Prépare 24 octets |
| `RandomNumberGenerator…GetBytes($b)` | Les remplit avec le générateur cryptographique de Windows |
| `ToBase64String($b)` | Convertit les octets en texte (≈ 32 caractères) |
| `-replace '[+/=]', ''` | Retire les 3 caractères non alphanumériques du Base64 |

**Résultat attendu** : une trentaine de lettres et chiffres.

Range-le dans ton **gestionnaire de mots de passe**. Il n'ira **que** dans le secret GitHub
`POSTGRES_PASSWORD`, jamais dans le projet.

## 6.4 Environment et secrets GitHub

**Objectif** : stocker chez GitHub tout ce dont le workflow a besoin pour déployer.

**Pourquoi un Environment** : un *Environment* GitHub (`production`) regroupe des secrets et variables
qui ne sont accessibles **qu'aux jobs qui le déclarent**. Bonus : GitHub y garde l'historique des
déploiements, et on peut exiger une validation manuelle avant chaque mise en prod.

**Secrets ou variables ?**

| | Secrets | Variables |
|---|---|---|
| Pour | mots de passe, clés, adresses à ne pas publier | valeurs non sensibles |
| Dans les logs | masqués (`***`) | affichées en clair |
| Relecture | **jamais** réaffichés après enregistrement (on peut seulement les remplacer) | lisibles et modifiables |
| Dans le workflow | `${{ secrets.NOM }}` | `${{ vars.NOM }}` |

**Création** : repo GitHub → **Settings** → **Environments** → **New environment** → `production`.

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

Pour copier la clé privée sans la retaper ni l'ouvrir dans un éditeur, dans PowerShell sur ton PC :

```powershell
Get-Content "$env:USERPROFILE/.ssh/deploy_demo" -Raw | Set-Clipboard
```

`-Raw` lit le fichier d'un bloc en conservant les retours à la ligne (indispensables dans une clé
privée) ; `Set-Clipboard` le place dans le presse-papiers. Fais ensuite Ctrl+V dans le champ GitHub.

**Environment variables**

| Nom | Valeur |
|---|---|
| `APP_DOMAIN` | `demo.<domaine>` |
| `POSTGRES_DB` | `demo-books` |

> 💡 Option démo : dans l'environnement, coche **Required reviewers** et mets-toi. Chaque déploiement
> attendra ton clic « Approve » dans l'onglet Actions. Très parlant pour les stagiaires : on voit
> concrètement la « porte » entre le build et la prod. (Gratuit sur un repo **public** ; sur un repo
> privé il faut un plan payant.)

**Permissions des workflows** : **Settings → Actions → General → Workflow permissions** → laisse
« Read repository contents and packages permissions ». C'est le principe du **moindre privilège** :
par défaut le `GITHUB_TOKEN` ne fait que lire, et c'est le workflow lui-même qui demande
explicitement `packages: write`, uniquement pour le job qui publie les images.

## 6.5 Le workflow

**Objectif** : décrire toute la chaîne build → publication → déploiement → vérification dans un
fichier versionné avec le code.

Crée `.github/workflows/deploy.yml` à la racine du repo (GitHub exécute automatiquement tout fichier
YAML placé dans `.github/workflows/`) :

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
> ⚠️ Règle YAML : la structure est définie par l'indentation, en **espaces uniquement**, jamais de
> tabulations.

### Vocabulaire GitHub Actions

| Terme | Sens |
|---|---|
| **workflow** | Le fichier entier : un processus automatisé |
| **job** | Un bloc de travail qui tourne sur sa **propre machine virtuelle** neuve (*runner*) ; ici `build` et `deploy` |
| **step** | Une étape d'un job : soit une action réutilisable (`uses:`), soit un script shell (`run:`) |
| `${{ … }}` | Expression évaluée **par GitHub avant** l'exécution (secrets, variables, infos du commit) |

### En-tête : quand et comment le workflow se lance

| Élément | Rôle |
|---|---|
| `on: push: branches: [main]` | Déclencheur : chaque push sur `main` lance le workflow. Les autres branches ne déploient pas |
| `workflow_dispatch` | Ajoute un bouton **Run workflow** dans l'onglet Actions : redéployer sans nouveau commit |
| `concurrency: group: production` | Un seul workflow de ce groupe tourne à la fois ; les suivants attendent leur tour |
| `cancel-in-progress: false` | On **n'annule pas** le déploiement en cours : l'interrompre au milieu d'un `compose up` laisserait la prod dans un état intermédiaire |

### Job `build` : construire et publier les images

| Élément | Rôle |
|---|---|
| `strategy: matrix: include:` | Le même job tourne **deux fois en parallèle**, une fois par ligne : `api` avec `./bend`, `front` avec `./fend`. `${{ matrix.service }}` et `${{ matrix.context }}` prennent la valeur de la ligne |
| `runs-on: ubuntu-latest` | Machine virtuelle Linux fournie par GitHub, avec Docker déjà installé |
| `permissions: contents: read, packages: write` | **Moindre privilège** : le `GITHUB_TOKEN` de ce job peut lire le code et publier sur GHCR, rien d'autre |
| `actions/checkout` | Récupère le code du commit sur la machine virtuelle |
| `${GITHUB_REPOSITORY,,}` | `GITHUB_REPOSITORY` vaut `ByaSebastien/TI_Java2026_FS_Docker` ; la syntaxe bash `,,` le passe en minuscules, format exigé par GHCR |
| `>> "$GITHUB_ENV"` | Écrire `NOM=valeur` dans ce fichier crée une variable disponible pour les steps suivants (`${{ env.IMAGE }}`) |
| `setup-buildx-action` | Active **Buildx**, le moteur de build avancé de Docker, nécessaire pour le cache `gha` |
| `login-action` | Se connecte à `ghcr.io` avec `github.actor` (l'utilisateur qui a déclenché le workflow) et le `GITHUB_TOKEN` (créé automatiquement pour ce job, détruit à la fin) |
| `build-push-action` : `context` | Dossier qui contient le `Dockerfile` |
| `push: true` | Envoie l'image sur GHCR après le build |
| `tags` : `:${{ github.sha }}` | Tag **immuable** : le SHA du commit (`0b1f331…`). Chaque version reste identifiable et récupérable |
| `tags` : `:latest` | Tag **mobile** : pointe toujours vers la dernière version, pratique pour un test rapide |
| `cache-from` / `cache-to: type=gha` | Stocke les couches Docker dans le cache de GitHub Actions. Tant que `pom.xml` ou `package.json` ne changent pas, les dépendances Maven/npm ne sont pas retéléchargées |
| `mode=max` | Met en cache **toutes** les couches, y compris celles des étapes intermédiaires des builds multi-stage |
| `scope=${{ matrix.service }}` | Un cache séparé par service : l'API et le front ne s'écrasent pas mutuellement |

### Job `deploy` : mettre en production

| Élément | Rôle |
|---|---|
| `needs: build` | Ce job attend la fin de `build` et ne démarre que si les **deux** images sont publiées. Jamais de prod à moitié à jour |
| `environment: name: production` | Donne accès aux secrets/variables de l'Environment (6.4), applique la validation manuelle si elle est activée, et enregistre le déploiement dans l'historique |
| `url: https://${{ vars.APP_DOMAIN }}` | Lien cliquable affiché dans l'interface GitHub à côté du déploiement |
| `permissions: packages: read` | Ce job ne publie rien : il lit seulement. Son token servira au VPS pour **tirer** les images |
| `env:` au niveau du job | `SSH_HOST`, `SSH_USER`, `APP_DIR` disponibles dans tous les steps du job |

**Step « Configurer SSH »** : la machine virtuelle est neuve, elle ne connaît ni ta clé ni ton VPS.

| Ligne | Rôle |
|---|---|
| `install -m 700 -d ~/.ssh` | Crée le dossier `.ssh` avec les droits exigés par SSH |
| `printf '%s\n' "$SSH_PRIVATE_KEY" > ~/.ssh/id_ed25519` | Écrit la clé privée. `printf '%s\n'` écrit la valeur telle quelle et garantit le retour à la ligne final requis par le format de clé. `id_ed25519` est le nom que SSH essaie par défaut : pas besoin de `-i` ensuite |
| `chmod 600 …` | Clé lisible par son seul propriétaire, sinon SSH refuse de l'utiliser |
| `printf … > ~/.ssh/known_hosts` | Enregistre l'identité du VPS (6.3) : la connexion n'aboutira qu'avec le vrai serveur |

**Step « Générer le .env de production »**

Le `.env` de prod n'existe **nulle part** dans le repo : il est fabriqué à chaque déploiement à partir
des secrets et variables, puis copié sur le VPS.

| Ligne | Rôle |
|---|---|
| `env: POSTGRES_PASSWORD: ${{ secrets… }}` | GitHub place le secret dans une **variable d'environnement** du step |
| `{ echo …; } > .env.prod` | Toutes les lignes `echo` sont regroupées et écrites d'un coup dans `.env.prod` |
| `IMAGE_PREFIX=ghcr.io/${GITHUB_REPOSITORY,,}` | Préfixe des images, utilisé par `docker-compose.prod.yml` |
| `IMAGE_TAG=${GITHUB_SHA}` | Le SHA du commit : le VPS tirera **exactement** les images construites par ce workflow |

> 🎓 Pour les stagiaires — **pourquoi jamais `${{ }}` dans un script `run:`** : GitHub remplace
> `${{ … }}` par sa valeur **dans le texte du script, avant** que bash ne le lise. Si une valeur
> contenait par exemple `"; rm -rf ~; echo "`, ce texte deviendrait du code exécuté : c'est une
> **injection de commande**. En passant par `env:`, la valeur arrive dans une variable
> (`"${POSTGRES_PASSWORD}"`) que bash traite toujours comme une **donnée**, jamais comme du code.

**Step « Copier les fichiers sur le VPS »**

| Ligne | Rôle |
|---|---|
| `scp docker-compose.prod.yml …:${APP_DIR}/docker-compose.yml` | Envoie le compose de prod, renommé `docker-compose.yml` pour que `docker compose` le trouve sans option `-f` |
| `scp .env.prod …:${APP_DIR}/.env` | Envoie le `.env`, nom lu automatiquement par Docker Compose |

Le VPS ne contient donc **que** ces deux fichiers : pas de code source, pas de `git clone`. Tout le
reste est dans les images.

**Step « Déployer »**

| Ligne | Rôle |
|---|---|
| `ssh "${SSH_USER}@${SSH_HOST}" bash -s <<EOF … EOF` | Ouvre une connexion et envoie à un `bash` distant tout le texte entre `<<EOF` et `EOF` (un *heredoc*). Les `${…}` sont remplacés **côté runner** avant l'envoi : le VPS reçoit des valeurs, sans avoir besoin de connaître les variables |
| `set -euo pipefail` | Arrêt immédiat à la première erreur (`-e`), sur variable inconnue (`-u`) ou sur échec dans un pipe (`pipefail`) : le job passe au rouge au lieu de continuer |
| `cd "${APP_DIR}"` | Se place dans `/opt/apps/demo-books` |
| `chmod 600 .env` | Le `.env` (mot de passe de la base) n'est lisible que par `deploy` |
| `echo "${GHCR_TOKEN}" \| docker login … --password-stdin` | Connexion à GHCR avec le token éphémère du job. `--password-stdin` lit le token sur l'entrée standard : il n'apparaît jamais dans la liste des processus |
| `docker compose pull` | Télécharge les images au tag `IMAGE_TAG` |
| `docker compose up -d --remove-orphans` | Recrée **uniquement** les conteneurs dont l'image ou la config a changé, en arrière-plan (`-d`). `--remove-orphans` supprime les conteneurs d'anciens services retirés du compose |
| `docker logout ghcr.io` | Efface l'identifiant enregistré : **rien de durable** ne reste sur le VPS (et le token expire de toute façon à la fin du job) |
| `docker image prune -f` | Supprime les images qui ne sont plus utilisées par aucun conteneur, pour ne pas remplir le disque au fil des déploiements. `-f` évite la question de confirmation |

**Step « Vérifier que l'appli répond »**

| Ligne | Rôle |
|---|---|
| `for i in $(seq 1 24)` | Jusqu'à 24 tentatives… |
| `curl -fsS "https://${APP_DOMAIN}/api/book"` | Appelle l'API **par l'extérieur**, comme un vrai visiteur : DNS → Traefik → HTTPS → nginx → Spring → PostgreSQL. `-f` : échoue si le code HTTP est une erreur ; `-sS` : silencieux sauf message d'erreur |
| `exit 0` | Dès que l'API répond, le job est vert |
| `sleep 5` | … espacées de 5 secondes : 24 × 5 s = 2 minutes laissées à Spring Boot pour démarrer et à Traefik pour obtenir le certificat |
| `exit 1` | Au-delà, le job passe au **rouge** : un déploiement n'est « réussi » que si l'appli répond réellement |

> 💡 À retenir : le workflow ne s'arrête pas à « les commandes se sont exécutées », il vérifie le
> **résultat visible par l'utilisateur**. C'est la différence entre déployer et livrer.

## 6.6 Pousser et suivre le premier déploiement

**Objectif** : versionner le workflow, ce qui déclenche aussitôt le premier déploiement.

**Commandes** — dans PowerShell sur ton PC, à la racine du repo :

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

1. `Build api` et `Build front` tournent en parallèle. Le premier build prend quelques minutes
   (3–5 min) car le cache est vide ; les suivants prennent ≈ 30 s pour l'API et ≈ 1 min pour le
   front grâce au cache ;
2. puis `Deploy production` démarre (si la validation manuelle est activée : **Review deployments** →
   **Approve and deploy**) ;
3. au premier accès à `demo.<domaine>`, Traefik demande le certificat HTTPS à Let's Encrypt. C'est
   pour couvrir ce délai et le démarrage de Spring Boot que le `curl` final réessaie pendant 2 minutes :
   tu verras quelques lignes `En attente du démarrage...` puis `✅ L'API répond`.

**Résultat attendu** : tout est vert. Ouvre `https://demo.<domaine>` 🎉

**Vérification depuis l'extérieur** (Git Bash, WSL ou le VPS) :

```bash
curl -s https://demo.<domaine>/api/book          # JSON des livres
```

```bash
curl -sI http://demo.<domaine>/ | head -2        # 308 Permanent Redirect vers https
```

| Commande | Ce qu'elle prouve |
|---|---|
| `curl -s …/api/book` | Toute la chaîne fonctionne jusqu'à la base : on reçoit le JSON des livres |
| `curl -sI http://…` | `-I` ne demande que les en-têtes : l'accès en `http://` est redirigé (308) vers `https://` |

Le certificat est émis par **Let's Encrypt**, valable 90 jours et renouvelé automatiquement par
Traefik (le HTTPS vient entièrement de la config de l'étape 4, voir
[07](07-deploiement-verifications.md#dou-vient-le-https-)).

> 💡 À retenir : désormais, **déployer = pousser sur `main`**. Chaque version en ligne correspond à un
> commit précis, visible dans l'onglet Actions et dans le `IMAGE_TAG` du `.env` sur le VPS.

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
