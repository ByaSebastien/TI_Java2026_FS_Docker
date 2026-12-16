# Étape 4 — Infra : Traefik + Portainer

**Objectif** : une stack « infra » installée **une seule fois**, indépendante des applis.
Les applis déployées ensuite n'auront qu'à rejoindre le réseau `proxy` et déclarer des labels.

```
/opt/infra/
├── docker-compose.yml
├── .env
└── traefik/
    ├── traefik.yml          (configuration statique)
    └── letsencrypt/         (certificats, créé au démarrage)
```

---

## 4.1 Les 4 notions Traefik à comprendre

| Notion | Rôle | Chez nous |
|---|---|---|
| **EntryPoint** | Port d'écoute | `web` (:80) → redirige vers `websecure` (:443) |
| **Router** | Règle « quelle requête va où » | `Host(\`demo.<domaine>\`)`, `PathPrefix(\`/api\`)` |
| **Middleware** | Transformation en chemin | retirer `/api`, mot de passe, redirection… |
| **Service** | Le conteneur cible + son port | `api:8080`, `front:80`, `portainer:9000` |

La **configuration statique** (`traefik.yml`) définit les entrypoints et Let's Encrypt.
La **configuration dynamique** (routers, middlewares, services) est lue dans les **labels Docker**
des conteneurs, à chaud : pas besoin de redémarrer Traefik quand une appli arrive.

---

## 4.2 Créer le réseau partagé

```bash
docker network create proxy
```

Ce réseau est **externe** aux stacks : il survit à un `docker compose down` et toutes les applis
peuvent s'y brancher.

## 4.3 Configuration statique de Traefik

```bash
mkdir -p /opt/infra/traefik/letsencrypt
nano /opt/infra/traefik/traefik.yml
```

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

> ⚠️ Remplace bien l'e-mail : Let's Encrypt **refuse** les adresses d'exemple et aucun certificat
> ne serait délivré. Remplacement rapide :
> `sed -i 's/ton-email@exemple.com/TON_ADRESSE/' /opt/infra/traefik/traefik.yml`
> puis `grep email /opt/infra/traefik/traefik.yml` pour vérifier.

> 💡 Pendant les tests, tu peux éviter les limites de Let's Encrypt (5 échecs/heure) en ajoutant
> sous `acme:` la ligne `caServer: https://acme-staging-v02.api.letsencrypt.org/directory`.
> Les certificats seront « non fiables » dans le navigateur, mais ça valide la mécanique.
> Retire la ligne et supprime `letsencrypt/acme.json` une fois que tout marche.

## 4.4 Mot de passe du dashboard Traefik

```bash
sudo apt install -y apache2-utils
htpasswd -nB admin
```

Tape le mot de passe deux fois (rien ne s'affiche). La commande affiche une ligne du genre
`admin:$2y$05$abc...` : c'est le mot de passe **chiffré** (on ne peut pas retrouver le mot de passe à
partir de lui). Copie la ligne entière pour le `.env`, et note le vrai mot de passe dans ton
gestionnaire de mots de passe.

## 4.5 Le fichier `.env`

```bash
nano /opt/infra/.env
```

```dotenv
DOMAIN=mondomaine.be
# Entre apostrophes simples : sinon Compose essaie d'interpréter les "$" du hash
TRAEFIK_DASHBOARD_AUTH='admin:$2y$05$remplace-par-ton-hash'
```

Protège le fichier (lisible seulement par toi) :

```bash
chmod 600 /opt/infra/.env
ls -l /opt/infra/.env
```

Attendu : `-rw-------`.

## 4.6 Démarrer Traefik seul

On démarre d'abord **Traefik seul** et on le valide : en cas de souci, on sait d'où il vient.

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

| Partie | Rôle |
|---|---|
| `image: traefik:v3.6` | Les versions antérieures à 3.6.1 ne parlent pas avec Docker 29 |
| `restart: unless-stopped` | Redémarre seul après un crash ou un reboot du VPS |
| `no-new-privileges` | Le conteneur ne peut pas obtenir plus de droits qu'au départ |
| `ports: 80, 443` | **Le seul conteneur du serveur qui ouvre des ports** |
| `docker.sock:ro` | Traefik lit (lecture seule) la liste des conteneurs et leurs labels |
| `networks: proxy` + `external: true` | Branché sur le réseau partagé créé en 4.2 |
| `labels` | `traefik.<domaine>` → dashboard, protégé par le mot de passe du `.env` |

Vérifier la configuration finale (variables du `.env` remplacées) :

```bash
cd /opt/infra
docker compose config
```

> Les `$$` affichés dans le hash sont normaux : c'est la façon dont Compose affiche les `$` échappés.

Démarrer et contrôler :

```bash
docker compose up -d
docker compose ps
docker compose logs traefik
```

Dans les logs, on doit voir la demande de certificat :
`Registering the account` → `Obtaining bundled SAN certificate. domains=traefik.<domaine>` →
`Trying to solve HTTP-01`. Quelques secondes plus tard :

```bash
docker compose logs traefik | grep -Ei "certificate|acme|error"
```

> La ligne `WRN ... encoded characters` au démarrage est un avertissement sur une option avancée : à ignorer.

**Tests dans le navigateur :**
- `https://traefik.<domaine>` → cadenas 🔒, demande `admin` + mot de passe, puis dashboard ;
- `http://traefik.<domaine>` → redirigé automatiquement vers `https://`.

Dans le dashboard, à montrer aux stagiaires : **HTTP → Routers** (`dashboard@docker`) et **Middlewares** (`dashboard-auth`).

## 4.7 Ajouter Portainer

Remplace le contenu de `docker-compose.yml` (dans `nano`, `Ctrl+K` maintenu efface les lignes) par :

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

- **Pas de `ports:`** pour Portainer : accessible uniquement via Traefik, en HTTPS.
- `loadbalancer.server.port=9000` : le port de Portainer **dans** le réseau Docker.
- `portainer-data` : volume qui conserve ses réglages.
- `lts` : version « support long terme ».

## 4.8 Initialiser Portainer — ⏱️ dans les 5 minutes

Par sécurité, Portainer se **verrouille** si l'admin n'est pas créé dans les 5 minutes après son
démarrage. Prépare navigateur et mot de passe (12+ caractères) **avant** :

```bash
cd /opt/infra
docker compose up -d
```

Puis ouvre tout de suite `https://portainer.<domaine>`.

1. **Jeton d'installation** : la page demande un *token*. Il est affiché dans les logs du conteneur
   (protection : seul l'admin du serveur peut le lire, personne ne peut « voler » l'installation) :
   ```bash
   docker compose logs portainer | grep -i token
   ```
2. **Compte admin** : nom d'utilisateur + mot de passe (à noter dans le gestionnaire de mots de passe).
3. **Set up Edge Compute** : sert à gérer *d'autres* serveurs à distance → laisser désactivé, **Skip**.
4. Environnement **`local`** → **Containers** : `traefik` et `portainer` en **running**.

> Message « timed out for security purposes » : `docker compose restart portainer`, refaire le `grep`
> (un nouveau jeton peut être généré) et recommencer.

## 4.9 Vérifier

- `http://portainer.<domaine>` → redirigé vers **https** avec un cadenas valide
- `https://traefik.<domaine>` → demande login/mot de passe, puis affiche le dashboard
- `https://nimportequoi.<domaine>` → `404 page not found` (normal : aucun router ne correspond)

## 4.10 (Optionnel) Restreindre Portainer à ton IP

Ajoute ces labels à `portainer` puis `docker compose up -d` :

```yaml
      - traefik.http.middlewares.admin-ip.ipallowlist.sourcerange=<ton-ip-publique>/32
      - traefik.http.routers.portainer.middlewares=admin-ip
```

Pratique pour la sécurité, mais gênant si tu fais la démo depuis un autre réseau : à toi de voir.

## 🛠️ Dépannage

| Symptôme | Cause probable |
|---|---|
| Traefik log `client version 1.24 is too old` | Docker Engine 29+ exige une API récente : utilise Traefik **≥ v3.6.1** |
| Certificat « TRAEFIK DEFAULT CERT » | DNS pas encore propagé, port 80 bloqué, ou limite Let's Encrypt atteinte → voir `docker compose logs traefik` |
| `404 page not found` sur un sous-domaine attendu | label `traefik.enable=true` manquant, faute dans `Host()`, ou conteneur pas sur le réseau `proxy` |
| `Bad Gateway` | mauvais port dans `loadbalancer.server.port`, ou le conteneur cible a planté |
| Le dashboard redemande le mot de passe en boucle | hash mal copié dans `.env` (apostrophes simples oubliées) |

## ✅ Checklist

- [ ] Réseau `proxy` créé
- [ ] `https://traefik.<domaine>` protégé par mot de passe
- [ ] `https://portainer.<domaine>` accessible, compte admin créé
- [ ] Certificats Let's Encrypt valides (cadenas)
- [ ] Le fichier `.env` est en `chmod 600`
