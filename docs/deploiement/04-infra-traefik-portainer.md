# Étape 4 — Infra : Traefik + Portainer

**Objectif** : installer **une seule fois** une stack « infra » indépendante des applis :
- **Traefik**, le reverse proxy qui reçoit tout le trafic web et gère le HTTPS ;
- **Portainer**, une interface web pour voir et piloter les conteneurs.

**Pourquoi une stack séparée** : l'infra vit plus longtemps que les applis. On peut déployer,
mettre à jour ou supprimer une appli sans jamais toucher à Traefik. Chaque appli déployée ensuite
n'aura qu'à **rejoindre le réseau `proxy`** et **déclarer quelques labels** : Traefik la découvre
tout seul et lui fournit un certificat HTTPS.

```
                 Internet
                    │  :80 / :443
                    ▼
             ┌─────────────┐
             │   Traefik   │  seul conteneur qui ouvre des ports
             └──────┬──────┘
                    │  réseau Docker « proxy »
       ┌────────────┼──────────────┐
       ▼            ▼              ▼
  dashboard     Portainer     applis à venir
  (interne)     (:9000)       (front, api…)
```

Arborescence sur le VPS :

```
/opt/infra/
├── docker-compose.yml
├── .env
└── traefik/
    ├── traefik.yml          (configuration statique)
    └── letsencrypt/         (certificats, créé au démarrage)
```

Toutes les commandes de ce guide se tapent **connecté au VPS (`ssh vps`)**.

---

## 4.1 Les 4 notions Traefik à comprendre

| Notion | Rôle | Chez nous |
|---|---|---|
| **EntryPoint** | Port d'écoute | `web` (:80) → redirige vers `websecure` (:443) |
| **Router** | Règle « quelle requête va où » | `Host(\`demo.<domaine>\`)`, `PathPrefix(\`/api\`)` |
| **Middleware** | Transformation en chemin | retirer `/api`, mot de passe, redirection… |
| **Service** | Le conteneur cible + son port | `api:8080`, `front:80`, `portainer:9000` |

Le trajet d'une requête suit toujours cet ordre :

```
requête ──► EntryPoint ──► Router (la règle correspond ?) ──► Middlewares ──► Service (conteneur)
```

Traefik a deux niveaux de configuration :

| Niveau | Où | Quand c'est lu | Contenu |
|---|---|---|---|
| **Statique** | `traefik.yml` | Au démarrage uniquement | EntryPoints, Let's Encrypt, providers |
| **Dynamique** | Labels Docker des conteneurs | En continu, à chaud | Routers, middlewares, services |

> 💡 À retenir : quand une nouvelle appli démarre avec ses labels, Traefik la voit immédiatement.
> On ne redémarre **jamais** Traefik pour ajouter une appli.

---

## 4.2 Créer le réseau partagé

**Objectif** : créer le réseau Docker sur lequel Traefik et toutes les applis se rencontrent.

**Pourquoi** : Traefik doit pouvoir joindre les conteneurs des applis. Chaque stack Compose crée
par défaut son propre réseau privé, invisible des autres. Un réseau commun, créé à la main, sert de
« couloir » partagé entre toutes les stacks.

```bash
docker network create proxy
```

| Élément | Rôle |
|---|---|
| `docker network create` | Crée un réseau Docker (type `bridge` par défaut) |
| `proxy` | Nom du réseau, réutilisé dans tous les `docker-compose.yml` |

Ce réseau est **externe** aux stacks : aucune stack ne le possède. Il survit donc à un
`docker compose down`, et n'importe quelle appli peut s'y brancher en le déclarant `external: true`.

**Résultat attendu** : la commande affiche l'identifiant du réseau. `docker network ls` le liste.

---

## 4.3 Configuration statique de Traefik

**Objectif** : écrire `traefik.yml`, qui définit les ports d'écoute, le HTTPS automatique et la
façon dont Traefik découvre les conteneurs.

```bash
mkdir -p /opt/infra/traefik/letsencrypt
```

| Élément | Rôle |
|---|---|
| `mkdir -p` | Crée le dossier et tous ses parents manquants, sans erreur s'ils existent déjà |
| `letsencrypt/` | Recevra `acme.json`, le fichier où Traefik stocke les certificats |

```bash
nano /opt/infra/traefik/traefik.yml
```

Colle le contenu suivant, **en mettant directement ta vraie adresse e-mail** à la ligne `email:`.

```yaml
# Configuration statique Traefik — lue au démarrage uniquement

api:
  dashboard: true            # dashboard exposé plus bas via un router protégé

entryPoints:
  web:
    address: ":80"
    http:
      redirections:          # tout le HTTP est redirigé vers HTTPS
        entryPoint:
          to: websecure
          scheme: https
  websecure:
    address: ":443"
    http:
      tls:
        certResolver: letsencrypt   # certificat automatique pour chaque router HTTPS

providers:
  docker:
    exposedByDefault: false  # un conteneur n'est exposé QUE s'il a le label traefik.enable=true
    network: proxy           # réseau utilisé pour joindre les conteneurs

certificatesResolvers:
  letsencrypt:
    acme:
      email: ton-email@exemple.com      # ← à remplacer par une VRAIE adresse
      storage: /letsencrypt/acme.json
      httpChallenge:
        entryPoint: web

log:
  level: INFO

accessLog: {}
```

### Explication bloc par bloc

**`api.dashboard: true`** — active le tableau de bord de Traefik. Il n'est pas publié directement :
on l'exposera en 4.6 via un router protégé par mot de passe.

**`entryPoints`** — les portes d'entrée de Traefik.

| Élément | Rôle |
|---|---|
| `web` / `address: ":80"` | Écoute le HTTP classique |
| `redirections` → `to: websecure`, `scheme: https` | Toute requête HTTP reçoit une redirection vers la même URL en `https://`. Personne ne navigue en clair |
| `websecure` / `address: ":443"` | Écoute le HTTPS |
| `tls.certResolver: letsencrypt` | Active TLS sur **tous** les routers de cet entrypoint et leur fait obtenir un certificat via le resolver `letsencrypt` défini plus bas |

**`providers.docker`** — Traefik lit sa configuration dynamique dans les labels Docker.

| Élément | Rôle |
|---|---|
| `exposedByDefault: false` | Un conteneur reste invisible tant qu'il n'a pas `traefik.enable=true`. La base de données, par exemple, n'est jamais publiée par accident |
| `network: proxy` | Si un conteneur est branché sur plusieurs réseaux, Traefik utilise son adresse sur `proxy`, le seul réseau qu'il partage avec lui |

**`certificatesResolvers.letsencrypt.acme`** — la mécanique d'obtention des certificats.

| Élément | Rôle |
|---|---|
| `email` | Identifie ton **compte ACME** chez Let's Encrypt. C'est l'adresse de contact de l'autorité : elle sert pour les avis importants sur ton compte et tes certificats (expiration, changements de service). Let's Encrypt exige une adresse réelle et valide |
| `storage: /letsencrypt/acme.json` | Fichier (dans le conteneur) où sont gardés le compte et les certificats. Il est monté depuis `traefik/letsencrypt/` : les certificats survivent aux redémarrages |
| `httpChallenge.entryPoint: web` | Méthode de preuve « HTTP-01 » : Let's Encrypt vérifie que tu contrôles le domaine en appelant `http://<sous-domaine>/.well-known/acme-challenge/...` sur le **port 80** |

> 💡 À retenir : c'est pour ce challenge que le **port 80 reste ouvert** alors que tout le site est
> en HTTPS. Traefik répond lui-même aux requêtes de vérification de Let's Encrypt avant d'appliquer
> la redirection.

**`log.level: INFO`** et **`accessLog: {}`** — journal de fonctionnement de Traefik (démarrage,
certificats) et journal de chaque requête reçue. Les deux se lisent avec `docker compose logs traefik`.

### Bonne pratique pour les essais : le serveur de test de Let's Encrypt

Let's Encrypt applique des **limites de débit** (nombre de demandes par heure et par domaine). Quand
tu fais des essais répétés (cours, démos, réinstallations), tu peux utiliser son environnement de
test en ajoutant sous `acme:` la ligne :

```yaml
      caServer: https://acme-staging-v02.api.letsencrypt.org/directory
```

Les certificats obtenus sont signés par une autorité de test : le navigateur les affiche « non
fiables », mais toute la mécanique est validée sans consommer tes quotas. Pour passer en réel,
retire la ligne, supprime `letsencrypt/acme.json` (il contient les certificats de test), puis
redémarre Traefik.

---

## 4.4 Mot de passe du dashboard Traefik

**Objectif** : générer l'identifiant chiffré qui protège le dashboard.

**Pourquoi** : le dashboard révèle toute l'architecture (domaines, conteneurs, règles). On le
protège par une authentification HTTP « Basic ». Traefik attend le mot de passe sous forme de
**hash** : il ne stocke jamais le mot de passe en clair.

```bash
sudo apt install -y apache2-utils
```

| Élément | Rôle |
|---|---|
| `apache2-utils` | Paquet qui fournit l'outil `htpasswd` (on n'installe pas Apache, juste ses utilitaires) |
| `-y` | Répond « oui » automatiquement à la confirmation |

```bash
htpasswd -nB admin
```

| Élément | Rôle |
|---|---|
| `-n` | Affiche le résultat à l'écran au lieu de l'écrire dans un fichier |
| `-B` | Utilise **bcrypt**, un algorithme de hachage lent volontairement, donc résistant aux attaques par force brute |
| `admin` | Nom d'utilisateur du dashboard |

Tape le mot de passe deux fois (rien ne s'affiche pendant la saisie, c'est voulu).

**Résultat attendu** : une ligne du genre `admin:$2y$05$abc...`. C'est le nom d'utilisateur suivi du
hash bcrypt. Un hash est à sens unique : on ne peut pas retrouver le mot de passe à partir de lui.
Copie la ligne entière pour le `.env`, et note le vrai mot de passe dans ton gestionnaire de mots de
passe.

---

## 4.5 Le fichier `.env`

**Objectif** : regrouper les valeurs propres à ce serveur (domaine, identifiants) hors du
`docker-compose.yml`.

**Pourquoi** : le `docker-compose.yml` décrit la structure, le `.env` contient les réglages et les
secrets. Compose lit automatiquement le `.env` placé à côté de lui et remplace les `${VARIABLE}`.

```bash
nano /opt/infra/.env
```

```dotenv
DOMAIN=mondomaine.be
# Entre apostrophes simples : sinon Compose essaie d'interpréter les "$" du hash
TRAEFIK_DASHBOARD_AUTH='admin:$2y$05$remplace-par-ton-hash'
```

| Variable | Rôle |
|---|---|
| `DOMAIN` | Ton domaine. Les sous-domaines `traefik.` et `portainer.` sont construits à partir de lui |
| `TRAEFIK_DASHBOARD_AUTH` | La ligne complète produite par `htpasswd` |

> 🎓 Pour les stagiaires : pourquoi les **apostrophes simples** ? Pour Compose, `$2y` ou `$05`
> ressemblent à des variables à remplacer. Entre apostrophes simples, la valeur est prise
> **littéralement** : chaque `$` du hash reste un `$`.

Protège le fichier (lisible seulement par toi) :

```bash
chmod 600 /opt/infra/.env
```

| Élément | Rôle |
|---|---|
| `6` (propriétaire) | Lecture + écriture |
| `0` (groupe) / `0` (autres) | Aucun accès |

```bash
ls -l /opt/infra/.env
```

**Résultat attendu** : `-rw-------`.

> 💡 À retenir : un `.env` contient des secrets. Il reste sur le serveur, en `chmod 600`, et ne
> se commite **jamais** dans Git.

---

## 4.6 Démarrer Traefik seul

**Objectif** : lancer Traefik, vérifier qu'il obtient son certificat et que le dashboard répond.

**Pourquoi d'abord seul** : on valide une brique à la fois. Une fois Traefik confirmé, tout ce qu'on
ajoute ensuite s'appuie sur une base qui fonctionne.

```bash
nano /opt/infra/docker-compose.yml
```

```yaml
services:
  traefik:
    image: traefik:v3.6            # 3.6.1 minimum avec Docker 29+ (testé : 3.6.25)
    container_name: traefik
    restart: unless-stopped
    security_opt:
      - no-new-privileges:true
    ports:
      - "80:80"
      - "443:443"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock:ro
      - ./traefik/traefik.yml:/etc/traefik/traefik.yml:ro
      - ./traefik/letsencrypt:/letsencrypt
    networks:
      - proxy
    labels:
      - traefik.enable=true
      - traefik.http.routers.dashboard.rule=Host(`traefik.${DOMAIN}`)
      - traefik.http.routers.dashboard.entrypoints=websecure
      - traefik.http.routers.dashboard.service=api@internal
      - traefik.http.routers.dashboard.middlewares=dashboard-auth
      - traefik.http.middlewares.dashboard-auth.basicauth.users=${TRAEFIK_DASHBOARD_AUTH}

networks:
  proxy:
    external: true
```

### Le service

| Partie | Rôle |
|---|---|
| `image: traefik:v3.6` | Branche 3.6 de Traefik, compatible avec l'API de Docker 29 (3.6.1 minimum) |
| `container_name: traefik` | Nom fixe, plus lisible dans `docker ps` et Portainer |
| `restart: unless-stopped` | Redémarre seul après un crash ou un reboot du VPS, sauf si tu l'as arrêté volontairement |
| `no-new-privileges` | Le conteneur ne peut pas obtenir plus de droits qu'au départ |
| `ports: 80, 443` | **Le seul conteneur du serveur qui ouvre des ports.** Tout le trafic web passe par lui |
| `docker.sock:ro` | Traefik lit (lecture seule) la liste des conteneurs et leurs labels : c'est ainsi qu'il découvre les applis |
| `traefik.yml:ro` | La configuration statique, en lecture seule |
| `./traefik/letsencrypt:/letsencrypt` | Persiste `acme.json` sur le disque du VPS |
| `networks: proxy` + `external: true` | Branché sur le réseau partagé créé en 4.2 ; `external` indique à Compose de l'utiliser sans le créer ni le supprimer |

### Les labels : Traefik se configure lui-même

| Label | Rôle |
|---|---|
| `traefik.enable=true` | Rend ce conteneur visible pour Traefik (cf. `exposedByDefault: false`) |
| `routers.dashboard.rule=Host(...)` | Le router `dashboard` répond aux requêtes vers `traefik.<domaine>` |
| `routers.dashboard.entrypoints=websecure` | Il écoute sur le 443, donc en HTTPS avec certificat automatique |
| `routers.dashboard.service=api@internal` | Il envoie vers le dashboard interne de Traefik (pas vers un conteneur) |
| `routers.dashboard.middlewares=dashboard-auth` | Il passe d'abord par le middleware d'authentification |
| `middlewares.dashboard-auth.basicauth.users=...` | Définit ce middleware avec l'utilisateur et le hash du `.env` |

### Vérifier la configuration finale

```bash
cd /opt/infra
docker compose config
```

**Pourquoi** : `docker compose config` affiche le fichier tel que Compose va réellement l'utiliser,
avec les variables du `.env` remplacées. C'est le moyen le plus sûr de relire le domaine et le hash.

**Résultat attendu** : `traefik.<ton-domaine>` dans la règle, et le hash dans le label `basicauth`,
où chaque `$` apparaît doublé en `$$`. C'est la notation d'échappement de Compose : `$$` veut dire
« un vrai caractère `$` ». Traefik recevra bien le hash d'origine.

### Démarrer et contrôler

```bash
docker compose up -d
```

| Élément | Rôle |
|---|---|
| `up` | Crée et démarre les conteneurs décrits dans le fichier |
| `-d` | Mode détaché : rend la main au terminal, les conteneurs tournent en arrière-plan |

```bash
docker compose ps
```

**Résultat attendu** : `traefik` avec le statut `Up` et les ports `80` et `443` publiés.

```bash
docker compose logs traefik
```

**Résultat attendu** : la demande de certificat se déroule en direct :
1. `Registering the account` : Traefik crée ton compte ACME avec ton adresse e-mail ;
2. `Obtaining bundled SAN certificate. domains=traefik.<domaine>` : il demande un certificat pour
   le sous-domaine trouvé dans le label `Host()` ;
3. `Trying to solve HTTP-01` : Let's Encrypt vient vérifier le domaine sur le port 80.

Quelques secondes plus tard, filtre les lignes utiles :

```bash
docker compose logs traefik | grep -Ei "certificate|acme|error"
```

| Élément | Rôle |
|---|---|
| `grep -E` | Expressions régulières étendues : la barre verticale entre les mots signifie « ou » |
| `-i` | Insensible à la casse |

**Résultat attendu** : le certificat est obtenu, sans ligne d'erreur.

### Tester dans le navigateur

- `https://traefik.<domaine>` → cadenas 🔒, demande `admin` + mot de passe, puis dashboard ;
- `http://traefik.<domaine>` → redirigé automatiquement vers `https://` (entrypoint `web`).

> 🎓 Pour les stagiaires : dans le dashboard, ouvre **HTTP → Routers** pour voir `dashboard@docker`
> (le suffixe `@docker` indique qu'il vient des labels), puis **Middlewares** pour voir
> `dashboard-auth`. C'est la traduction visuelle des labels qu'on vient d'écrire.

---

## 4.7 D'où vient le HTTPS de toutes les applis ?

Cette section explique la mécanique qui servira à **chaque** appli déployée sur ce serveur.

**1. Le certificat est activé sur l'entrypoint, pas dans l'appli.** Dans `traefik.yml`,
`websecure` porte `tls.certResolver: letsencrypt`. Tout router branché sur `websecure` hérite donc
du HTTPS et d'un certificat automatique.

**2. Côté appli, une seule ligne suffit** :

```yaml
      - traefik.http.routers.<nom>.entrypoints=websecure
```

Avec une règle `Host(...)`, Traefik sait pour quel nom de domaine demander le certificat. Aucun
fichier de certificat à copier, aucune config TLS dans le conteneur de l'appli : l'appli parle en
HTTP simple sur le réseau `proxy`, Traefik chiffre et déchiffre pour elle.

**3. Le déroulé du challenge HTTP-01**, au premier démarrage d'un router :

```
Traefik ──(1) « je veux un certificat pour demo.<domaine> »──► Let's Encrypt
Traefik ◄─(2) « prouve-le : sers ce jeton à telle URL »──────── Let's Encrypt
Let's Encrypt ──(3) GET http://demo.<domaine>/.well-known/acme-challenge/<jeton>
                    │  DNS → IP du VPS → port 80 → Traefik répond avec le jeton
Traefik ◄─(4) certificat signé, valable 90 jours ─────────────── Let's Encrypt
```

C'est pourquoi le DNS du sous-domaine doit pointer vers le VPS (étape [01](01-domaine-dns.md)) et
pourquoi le port 80 reste ouvert.

**4. Stockage** : compte et certificats sont écrits dans `/opt/infra/traefik/letsencrypt/acme.json`.
Au redémarrage, Traefik les relit au lieu de redemander.

**5. Renouvellement** : les certificats Let's Encrypt durent 90 jours. Traefik les renouvelle
automatiquement environ 30 jours avant l'échéance, sans aucune intervention.

> 💡 À retenir : déployer une appli en HTTPS = la mettre sur le réseau `proxy` + un router avec
> `Host(...)` et `entrypoints=websecure`. Traefik s'occupe du reste.

---

## 4.8 Ajouter Portainer

**Objectif** : ajouter Portainer à la stack infra, exposé uniquement via Traefik.

**Pourquoi Portainer** : il offre une vue graphique sur les conteneurs, leurs logs, volumes et
réseaux. Pratique pour superviser et pour montrer aux stagiaires ce qui tourne.

Remplace le contenu de `docker-compose.yml` par la version suivante. Dans `nano`, maintenir
`Ctrl+K` efface les lignes une à une, ce qui vide rapidement le fichier.

```yaml
services:
  traefik:
    image: traefik:v3.6
    container_name: traefik
    restart: unless-stopped
    security_opt:
      - no-new-privileges:true
    ports:
      - "80:80"
      - "443:443"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock:ro
      - ./traefik/traefik.yml:/etc/traefik/traefik.yml:ro
      - ./traefik/letsencrypt:/letsencrypt
    networks:
      - proxy
    labels:
      - traefik.enable=true
      - traefik.http.routers.dashboard.rule=Host(`traefik.${DOMAIN}`)
      - traefik.http.routers.dashboard.entrypoints=websecure
      - traefik.http.routers.dashboard.service=api@internal
      - traefik.http.routers.dashboard.middlewares=dashboard-auth
      - traefik.http.middlewares.dashboard-auth.basicauth.users=${TRAEFIK_DASHBOARD_AUTH}

  portainer:
    image: portainer/portainer-ce:lts
    container_name: portainer
    restart: unless-stopped
    security_opt:
      - no-new-privileges:true
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
      - portainer-data:/data
    networks:
      - proxy
    labels:
      - traefik.enable=true
      - traefik.http.routers.portainer.rule=Host(`portainer.${DOMAIN}`)
      - traefik.http.routers.portainer.entrypoints=websecure
      - traefik.http.services.portainer.loadbalancer.server.port=9000

networks:
  proxy:
    external: true

volumes:
  portainer-data:
```

| Partie | Rôle |
|---|---|
| `portainer-ce:lts` | Édition communautaire, version « support long terme » : stable, mises à jour de sécurité |
| **Pas de `ports:`** | Portainer n'est joignable que via Traefik, donc uniquement en HTTPS |
| `docker.sock` (sans `:ro`) | Portainer doit pouvoir **agir** sur Docker (démarrer, arrêter, supprimer), pas seulement lire |
| `portainer-data:/data` | Volume nommé qui conserve comptes et réglages entre les redémarrages |
| `routers.portainer.rule` + `entrypoints=websecure` | `portainer.<domaine>` en HTTPS, certificat automatique (cf. 4.7) |
| `loadbalancer.server.port=9000` | Le port sur lequel Portainer écoute **dans** le réseau Docker : Traefik y envoie les requêtes |
| `volumes: portainer-data:` (en bas) | Déclare le volume nommé, géré par Docker |

---

## 4.9 Initialiser Portainer

**Objectif** : démarrer Portainer et créer le compte administrateur.

**Pourquoi c'est encadré** : une instance Portainer neuve n'a pas encore d'administrateur. Le
premier qui ouvre la page pourrait créer ce compte et prendre le contrôle de Docker. Portainer
protège donc son initialisation de deux façons :
- une **fenêtre de 5 minutes** après le démarrage pour créer l'admin ;
- un **jeton d'installation** écrit dans ses logs, que seul l'administrateur du serveur peut lire.

Prépare ton navigateur et un mot de passe de 12 caractères minimum **avant** de lancer la commande.

```bash
cd /opt/infra
docker compose up -d
```

Compose compare le fichier à ce qui tourne : Traefik est inchangé et reste en place, seul Portainer
est créé.

Ouvre ensuite tout de suite `https://portainer.<domaine>`.

1. **Jeton d'installation** : la page demande un *token*. Récupère-le dans les logs du conteneur :
   ```bash
   docker compose logs portainer | grep -i token
   ```
   | Élément | Rôle |
   |---|---|
   | `docker compose logs portainer` | Affiche les logs du seul service `portainer` |
   | `grep -i token` | Garde les lignes contenant « token », quelle que soit la casse |

   Copie le jeton dans la page. Il prouve que la personne qui initialise Portainer a bien accès au
   serveur.
2. **Compte admin** : choisis un nom d'utilisateur et un mot de passe, puis note-les dans ton
   gestionnaire de mots de passe.
3. **Set up Edge Compute** : *Edge Compute* sert à piloter des serveurs **distants** (d'autres
   machines, des équipements sur le terrain) depuis ce Portainer, via un agent installé sur chacun.
   Ici, on gère un seul hôte : celui sur lequel Portainer tourne. Laisse désactivé et clique sur
   **Skip**.
4. Choisis l'environnement **`local`** : c'est le Docker de ce VPS, accessible via le
   `docker.sock` monté. Ouvre **Containers**.

**Résultat attendu** : `traefik` et `portainer` en **running**.

---

## 4.10 Vérifier

| Test | Résultat attendu | Ce que ça prouve |
|---|---|---|
| `http://portainer.<domaine>` | Redirigé vers **https**, cadenas valide | Redirection de l'entrypoint `web` + certificat obtenu |
| `https://traefik.<domaine>` | Demande login/mot de passe, puis dashboard | Middleware `basicauth` actif |
| `https://nimportequoi.<domaine>` | `404 page not found` | Aucun router ne correspond : Traefik ne sert que ce qui est déclaré |

---

## 4.11 (Optionnel) Restreindre Portainer à ton IP

**Objectif** : n'autoriser l'accès à Portainer que depuis ton adresse IP publique.

**Pourquoi** : Portainer donne le contrôle total de Docker. Le limiter à ton IP ajoute une couche de
défense en plus du mot de passe.

Ajoute ces labels au service `portainer` :

```yaml
      - traefik.http.middlewares.admin-ip.ipallowlist.sourcerange=<ton-ip-publique>/32
      - traefik.http.routers.portainer.middlewares=admin-ip
```

| Label | Rôle |
|---|---|
| `middlewares.admin-ip.ipallowlist.sourcerange` | Crée un middleware qui n'accepte que les IP listées. `/32` = exactement une adresse |
| `routers.portainer.middlewares=admin-ip` | Fait passer le router Portainer par ce middleware |

Puis applique :

```bash
docker compose up -d
```

Compose recrée Portainer avec ses nouveaux labels, Traefik les prend en compte à chaud.

> 💡 À retenir : c'est un compromis. Plus sûr, mais l'accès ne fonctionne que depuis ce réseau. Si
> tu fais la démo ailleurs, ajoute l'IP du lieu ou laisse cette option de côté.

---

## ✅ Checklist

- [ ] Réseau `proxy` créé
- [ ] `https://traefik.<domaine>` protégé par mot de passe
- [ ] `https://portainer.<domaine>` accessible, compte admin créé
- [ ] Certificats Let's Encrypt valides (cadenas)
- [ ] Le fichier `.env` est en `chmod 600`
