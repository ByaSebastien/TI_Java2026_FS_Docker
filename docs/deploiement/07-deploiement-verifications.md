# Étape 7 — Vérifications, sauvegardes, rollback et démo

À ce stade, la chaîne complète est en place : un `push` sur `main` construit les images, les publie
sur GHCR et les déploie sur le VPS. Ce guide sert à **prouver** que tout fonctionne comme prévu, puis
à mettre en place ce qui rend une prod sereine : des sauvegardes testées, une procédure de retour
arrière, et une routine de maintenance.

```
  PC ──push──▶ GitHub Actions ──images──▶ GHCR
                     │                      │
                     └──ssh + scp──▶ VPS ◀──┘ pull
                                     │
                     Internet ──443──▶ Traefik ──▶ front / api ──▶ db
```

## 7.1 Premier déploiement

**Objectif** : suivre le premier run du workflow jusqu'au vert.

Le push de l'étape 6 a déclenché le workflow. Dans l'onglet **Actions** du repo GitHub, tu vois :

1. `Build api` et `Build front` **en parallèle** (c'est la *matrix* du workflow). Le premier build
   prend environ 3 à 6 min, car toutes les couches Docker sont construites. Les suivants réutilisent
   le cache : ~30 s pour l'API, ~1 min pour le front ;
2. `Deploy production`, qui ne démarre qu'une fois les deux builds réussis (`needs: build`). Si tu as
   activé *Required reviewers* sur l'environnement `production`, il attend ta validation ;
3. tout en vert, avec le lien `https://demo.<domaine>` affiché sur le résumé du run (c'est le champ
   `environment.url` du workflow).

> 💡 À retenir : le dernier step du workflow appelle `https://<domaine>/api/book` pendant 2 minutes
> maximum. Un run vert signifie donc « l'appli répond réellement en HTTPS », pas seulement « les
> commandes se sont exécutées ».

## 7.2 Vérifications

On vérifie trois choses : ce qui est **visible** depuis Internet, ce qui tourne **sur le VPS**, et ce
que voient **Traefik** et **Portainer**.

### Depuis l'extérieur (dans PowerShell sur ton PC, et dans le navigateur)

**Objectif** : confirmer que seul ce qui doit être public l'est.

**Pourquoi** : l'architecture repose sur un principe simple : Traefik est la **seule porte d'entrée**
(ports 80 et 443). L'API et la base vivent sur des réseaux Docker internes. Ces tests le prouvent de
l'extérieur, exactement comme le verrait un visiteur ou un attaquant.

| Test | Résultat attendu | Ce que ça prouve |
|---|---|---|
| `https://demo.<domaine>` | L'appli Angular avec la liste des livres, cadenas valide | Le front est servi par Traefik avec un certificat Let's Encrypt |
| `https://demo.<domaine>/api/book` | Le JSON des livres | Le router `/api` envoie bien vers Spring, qui lit la base |
| `http://demo.<domaine>` | `308 Permanent Redirect` vers HTTPS | La redirection HTTP → HTTPS de Traefik est active |
| `Test-NetConnection <ip-vps> -Port 5432` | `TcpTestSucceeded : False` ✅ | La base n'est pas exposée |
| `Test-NetConnection <ip-vps> -Port 8080` | `TcpTestSucceeded : False` ✅ | L'API n'est joignable que via Traefik |

```powershell
Test-NetConnection <ip-vps> -Port 5432
```

```powershell
Test-NetConnection <ip-vps> -Port 8080
```

**Explication** :

- `Test-NetConnection` tente d'ouvrir une connexion TCP sur le port indiqué. Ici, **`False` est le
  résultat recherché** : aucun service n'écoute sur ces ports côté Internet, parce que le compose de
  prod ne contient aucune section `ports:` pour `db` et `api`.
- Il fait aussi un ping : `PingSucceeded : True` indique que la machine est en ligne. On obtient donc
  « le serveur répond, mais ce port est fermé » : c'est précisément la situation voulue.
- `308` (et non `301`) est le code de redirection permanente qui **conserve la méthode HTTP** : un
  `POST` reste un `POST` après la redirection.

### Sur le VPS (connecté au VPS, `ssh vps`)

**Objectif** : vérifier l'état des conteneurs, la version déployée et les droits sur les fichiers.

**Pourquoi `sudo -u deploy`** : `/opt/apps/demo-books` appartient à l'utilisateur `deploy`, celui que
GitHub Actions utilise. On exécute les commandes **en tant que** `deploy` : on voit exactement ce
qu'il voit, et on ne crée aucun fichier appartenant à un autre utilisateur dans son dossier.

```bash
cd /opt/apps/demo-books
sudo -u deploy docker compose ps
sudo grep IMAGE_TAG .env          # le SHA du commit déployé
sudo ls -la                        # -a : sinon .env (fichier caché) n'apparaît pas
```

| Commande | Rôle |
|---|---|
| `sudo -u deploy docker compose ps` | Liste les services du projet, leur état et leurs ports |
| `sudo grep IMAGE_TAG .env` | Affiche la version déployée. `sudo` est nécessaire car `.env` est lisible par `deploy` seul |
| `sudo ls -la` | Liste le dossier avec propriétaires et droits ; `-a` inclut les fichiers cachés (ceux qui commencent par un point, comme `.env`) |

**Résultat attendu** :

- 3 services `Up`, et `db` en `(healthy)` : le `healthcheck` (`pg_isready`) répond, et c'est cette
  condition qui a autorisé l'API à démarrer (`depends_on: condition: service_healthy`) ;
- colonne **PORTS** avec seulement `8080/tcp`, `5432/tcp`, `80/tcp`, **sans `0.0.0.0`**. La forme
  `0.0.0.0:5432->5432/tcp` voudrait dire « publié sur toutes les interfaces de la machine ». Ici, le
  port est seulement déclaré par l'image et reste interne au réseau Docker : rien n'est publié ;
- les images taguées avec **le même SHA** que `IMAGE_TAG` et que le commit du dernier run GitHub
  Actions. Chaque version déployée correspond ainsi à un commit précis, ce qui permet de savoir
  exactement ce qui tourne et de revenir à n'importe quelle version ;
- `.env` en `-rw------- deploy deploy` (droits `600`) : seul `deploy` peut le lire, car il contient le
  mot de passe de la base. C'est le workflow qui applique ce `chmod 600` à chaque déploiement.

### Dashboard Traefik (`https://traefik.<domaine>` → HTTP → Routers)

**Objectif** : voir comment Traefik a compris les labels de l'appli.

- `demo-books-api@docker` et `demo-books-front@docker` : `@docker` signifie que ces routers viennent
  des **labels** des conteneurs (provider Docker). Bouclier TLS vert, entrypoint `websecure` ;
- colonne **Priority** : `demo-books-api` ≈ 50, `demo-books-front` ≈ 28. Par défaut, Traefik prend
  comme priorité **la longueur de la règle**. `Host(...) && PathPrefix(/api)` est plus longue que
  `Host(...)`, donc plus prioritaire : `/api/...` va à Spring, tout le reste à Angular. C'est ce qui
  permet aux deux routers de partager le même domaine sans configuration supplémentaire ;
- `acme-http@internal` (défi Let's Encrypt) et `web-to-websecure@internal` (redirection HTTPS) sont
  les routers **internes** de Traefik lui-même, générés à partir de `traefik.yml`.

> 🎓 Pour les stagiaires : ouvre le router `demo-books-api` et repère le middleware
> `demo-books-api-strip`. Il retire `/api` avant de transmettre la requête : Spring reçoit `/book`,
> exactement comme en local.

### Portainer (`https://portainer.<domaine>`)

**Objectif** : observer l'appli depuis une interface graphique.

Stacks → `demo-books`. La stack est marquée **« Limited »** : cela signifie qu'elle a été créée en
dehors de Portainer (ici par `docker compose` lancé par GitHub Actions). Portainer la détecte et donne
accès aux conteneurs, aux logs et au terminal, mais ne gère pas son fichier compose.

C'est exactement la répartition voulue : **la source de vérité, c'est Git**. Toute modification passe
par un commit, donc elle est relue, tracée et rejouable. Portainer sert à **observer**, pas à modifier.

### D'où vient le HTTPS ?

L'appli ne contient aucune configuration TLS : tout est centralisé dans
`/opt/infra/traefik/traefik.yml` (voir [04](04-infra-traefik-portainer.md)).

| Réglage de `traefik.yml` | Effet |
|---|---|
| `web` → `redirections` vers `websecure` | Tout le HTTP est redirigé vers HTTPS |
| `websecure` → `tls.certResolver: letsencrypt` | **Tout** router sur `:443` reçoit un certificat automatiquement |
| `certificatesResolvers.letsencrypt` (HTTP challenge) | Let's Encrypt vérifie le domaine via le port 80, certificat 90 jours renouvelé seul |

Côté appli, `entrypoints=websecure` dans les labels suffit. Une 2ᵉ appli sur `autre.<domaine>` aura
son certificat de la même façon, et le wildcard DNS évite de toucher au DNS.

## 7.3 Sauvegarde de la base

**Pourquoi** : les données vivent dans le volume Docker `postgres-data`. Un volume persiste entre les
redémarrages, mais ce n'est **pas** une sauvegarde : un `docker compose down -v`, une corruption ou
une migration ratée l'affectent directement. Une sauvegarde est une **copie indépendante**, datée, et
qu'on sait restaurer.

Le plan :

```
 cron (3h) ──▶ script ──▶ pg_dump dans le conteneur db ──▶ gzip ──▶ /opt/backups/demo-books/AAAA-MM-JJ_HHMM.sql.gz
                                                                   (7 jours gardés)
```

### 1. Le dossier des sauvegardes (connecté au VPS, `ssh vps`)

**Objectif** : créer un dossier réservé à `deploy`.

```bash
sudo install -d -m 750 -o deploy -g deploy /opt/backups/demo-books
```

| Élément | Rôle |
|---|---|
| `install -d` | Crée le dossier (et ses parents) en une seule commande, avec droits et propriétaire |
| `-m 750` | `deploy` : lecture/écriture/accès ; groupe `deploy` : lecture/accès ; les autres : rien |
| `-o deploy -g deploy` | Propriétaire et groupe : c'est `deploy` qui exécutera le script |

Les dumps contiennent toutes les données de l'appli : seul `deploy` (et root) doit pouvoir les lire.

### 2. Le script

**Objectif** : un script qui produit un dump compressé, complet, et nettoie les anciens.

```bash
sudo nano /usr/local/bin/backup-demo-books.sh
```

`/usr/local/bin` est l'emplacement standard des scripts ajoutés par l'administrateur : ils sont hors
du gestionnaire de paquets et accessibles par leur chemin complet.

```bash
#!/usr/bin/env bash
# Sauvegarde de la base demo-books : dump compressé, rétention 7 jours
set -euo pipefail

APP_DIR=/opt/apps/demo-books
BACKUP_DIR=/opt/backups/demo-books
KEEP_DAYS=7
FILE="$BACKUP_DIR/$(date +%F_%H%M).sql.gz"

# En cas d'erreur, on supprime le fichier incomplet
trap 'rm -f "$FILE.tmp"' ERR

cd "$APP_DIR"
docker compose exec -T db sh -c 'pg_dump -U "$POSTGRES_USER" "$POSTGRES_DB"' | gzip > "$FILE.tmp"
mv "$FILE.tmp" "$FILE"

find "$BACKUP_DIR" -name '*.sql.gz' -mtime +"$KEEP_DAYS" -delete

echo "Sauvegarde OK : $FILE ($(du -h "$FILE" | cut -f1))"
```

| Ligne | Pourquoi |
|---|---|
| `set -euo pipefail` | `-e` : arrêt à la première erreur. `-u` : une variable non définie est une erreur. `-o pipefail` : un pipe échoue si **une** de ses commandes échoue. Sans `pipefail`, seul le code de `gzip` compterait : un `pg_dump` en échec produirait un `.gz` vide considéré comme réussi |
| `FILE=…$(date +%F_%H%M)…` | Un nom par exécution (ex. `2026-12-16_0300.sql.gz`) : les sauvegardes s'accumulent sans s'écraser et se trient par date |
| `trap '…' ERR` | Si une commande échoue, on supprime le fichier `.tmp` avant de sortir : pas de déchet dans le dossier |
| `exec -T db … pg_dump` | Le dump se fait **dans** le conteneur, avec les variables d'environnement qu'il possède déjà : aucun mot de passe dans le script. `-T` désactive le pseudo-terminal, indispensable quand la sortie part dans un pipe |
| `sh -c '…"$POSTGRES_USER"…'` | Les apostrophes empêchent l'hôte d'interpréter `$POSTGRES_USER` : c'est le shell **du conteneur** qui le remplace par sa propre valeur |
| `.tmp` puis `mv` | On écrit d'abord dans un fichier temporaire, puis on le renomme. `mv` dans un même dossier est instantané : un fichier `.sql.gz` n'existe donc **que s'il est complet** |
| `find … -mtime +7 -delete` | Rétention : supprime les dumps de plus de 7 jours, pour que le disque ne se remplisse pas. Le filtre `-name '*.sql.gz'` limite la suppression aux sauvegardes |
| `echo … du -h` | Une ligne de résumé avec la taille : utile en manuel et dans les logs de cron |

### 3. Rendre le script exécutable

```bash
sudo chmod 755 /usr/local/bin/backup-demo-books.sh
```

**Pourquoi** : un fichier créé avec `nano` n'a pas le droit d'exécution. `755` donne à root
lecture/écriture/exécution, et à tous les autres lecture/exécution. `deploy` peut donc **lancer** le
script, mais seul root peut le **modifier**. Lancer un script par son chemin (et via `sudo`) exige
ce bit d'exécution.

### 4. Test manuel

**Objectif** : lancer une sauvegarde à la main et vérifier son contenu.

```bash
sudo -u deploy /usr/local/bin/backup-demo-books.sh
```

```bash
sudo ls -l /opt/backups/demo-books/
```

```bash
sudo sh -c 'zcat /opt/backups/demo-books/*.sql.gz' | grep -A5 "COPY public.book"
```

| Commande | Rôle |
|---|---|
| `sudo -u deploy …` | Lance le script dans les mêmes conditions que cron : en tant que `deploy`, membre du groupe `docker` |
| `sudo ls -l …` | Montre le fichier créé, son propriétaire (`deploy`) et sa taille |
| `zcat` | Décompresse et affiche le dump sans créer de fichier |
| `grep -A5 "COPY public.book"` | Trouve le bloc qui contient les lignes de la table `book`, plus les 5 lignes suivantes |
| `sudo sh -c '…'` | Le joker `*` est développé par **le shell qui lance la commande**, et ce shell doit avoir le droit de lire le dossier. Le dossier est réservé à `deploy` (`750`) : on lance donc un shell root avec `sudo sh -c`, et c'est lui qui développe `*.sql.gz` en noms de fichiers réels |

**Résultat attendu** :

```
Sauvegarde OK : /opt/backups/demo-books/2026-12-16_1359.sql.gz (4,0K)
```

puis, dans le dump, `COPY public.book (id, title) FROM stdin;` suivi des livres de la base. Le dump
est du SQL lisible : c'est un format portable, restaurable sur n'importe quel PostgreSQL.

### 5. Tester la restauration (sans toucher à la prod)

**Pourquoi** : une sauvegarde jamais restaurée est une sauvegarde qu'on **espère**. On la restaure
dans une base temporaire `restore_test`, à côté de la vraie, dans le même conteneur. La prod n'est
jamais touchée.

```bash
cd /opt/apps/demo-books
sudo -u deploy docker compose exec -T db sh -c 'createdb -U "$POSTGRES_USER" restore_test'
sudo sh -c 'zcat /opt/backups/demo-books/<fichier>.sql.gz' | sudo -u deploy docker compose exec -T db sh -c 'psql -q -U "$POSTGRES_USER" -d restore_test'
sudo -u deploy docker compose exec -T db sh -c 'psql -U "$POSTGRES_USER" -d restore_test -c "SELECT * FROM book;"'
sudo -u deploy docker compose exec -T db sh -c 'dropdb -U "$POSTGRES_USER" restore_test'
```

| Étape | Rôle |
|---|---|
| `createdb … restore_test` | Crée une base vide à côté de la base de prod |
| `zcat … \| … psql -q -d restore_test` | Le dump décompressé est envoyé dans `psql`, qui rejoue le SQL dans `restore_test`. `-T` permet de recevoir ce flux par l'entrée standard ; `-q` rend `psql` silencieux |
| `psql … -c "SELECT * FROM book;"` | Vérifie que les données sont bien là |
| `dropdb … restore_test` | Supprime la base de test : on laisse le serveur propre |

**Résultat attendu** : pendant la restauration, `psql` affiche le résultat de deux fonctions :
`set_config` (réglages de session placés en tête du dump) et `setval` avec la valeur `51`. `setval`
remet la séquence `book_seq` à la valeur qu'elle avait au moment du dump. Elle vaut 51, et non 4,
car Hibernate réserve les identifiants **par paquets de 50** : il prend une plage d'ids en une seule
requête et les distribue ensuite en mémoire. Le `SELECT` affiche ensuite les livres.

### 6. Vraie restauration

**Objectif** : remplacer la base de prod par une sauvegarde.

```bash
cd /opt/apps/demo-books
sudo -u deploy docker compose stop api
sudo -u deploy docker compose exec -T db sh -c 'dropdb -U "$POSTGRES_USER" "$POSTGRES_DB" && createdb -U "$POSTGRES_USER" "$POSTGRES_DB"'
sudo sh -c 'zcat /opt/backups/demo-books/<fichier>.sql.gz' | sudo -u deploy docker compose exec -T db sh -c 'psql -q -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
sudo -u deploy docker compose start api
```

| Étape | Pourquoi |
|---|---|
| `stop api` | L'API ferme ses connexions : PostgreSQL refuse de supprimer une base en cours d'utilisation, et aucune écriture ne se mélange à la restauration |
| `dropdb … && createdb …` | Repart d'une base vide, pour que le dump soit rejoué sur un terrain propre |
| `zcat … \| psql` | Même méthode que le test, mais vers la vraie base |
| `start api` | L'API se reconnecte et sert les données restaurées |

> 💡 À retenir : c'est exactement la procédure du test, appliquée à `$POSTGRES_DB`. Avoir répété sur
> `restore_test` est ce qui permet de la lancer sereinement le jour où on en a besoin.

### 7. Planification avec cron

#### Activer le service cron

**Objectif** : s'assurer que le planificateur tourne maintenant et à chaque démarrage.

```bash
sudo systemctl enable --now cron
```

| Élément | Rôle |
|---|---|
| `enable` | Démarre automatiquement le service **à chaque démarrage** du VPS |
| `--now` | Le démarre aussi **tout de suite**, sans attendre un redémarrage |

Vérification :

```bash
systemctl is-active cron
systemctl is-enabled cron
```

**Résultat attendu** : `active` (il tourne) puis `enabled` (il redémarrera avec le serveur).

> Les mises à jour automatiques (unattended-upgrades) sont indépendantes de cron : sur Debian 12,
> elles passent par des timers systemd.

#### Le fichier de planification

```bash
sudo nano /etc/cron.d/demo-books-backup
```

```
# Sauvegarde quotidienne de la base demo-books, à 3h du matin
0 3 * * * deploy /usr/local/bin/backup-demo-books.sh 2>&1 | logger -t backup-demo-books
```

**Explication** : `/etc/cron.d/` contient des tâches planifiées système, une par fichier, faciles à
retrouver et à supprimer. Chaque ligne se lit ainsi :

```
0    3    *    *    *    deploy   /usr/local/bin/backup-demo-books.sh 2>&1 | logger -t backup-demo-books
│    │    │    │    │    │        └─ la commande
│    │    │    │    │    └─ l'utilisateur qui l'exécute (colonne propre à /etc/cron.d)
│    │    │    │    └─ jour de la semaine (0-7, * = tous)
│    │    │    └─ mois (1-12)
│    │    └─ jour du mois (1-31)
│    └─ heure (0-23)
└─ minute (0-59)
```

| Élément | Rôle |
|---|---|
| `0 3 * * *` | Tous les jours à 3h00, heure creuse pour l'appli |
| `deploy` | Le script tourne en tant que `deploy`, comme lors du test manuel |
| `2>&1` | Redirige les erreurs vers la sortie normale, pour tout récupérer au même endroit |
| `\| logger -t backup-demo-books` | Envoie cette sortie dans le journal système, avec l'étiquette (*tag*) `backup-demo-books` : on la retrouve ensuite avec `journalctl -t` |

Deux règles du format `/etc/cron.d` :

- **la dernière ligne doit se terminer par un retour à la ligne** : cron ne lit que les lignes
  complètes. Dans `nano`, appuie sur Entrée après la ligne de la tâche avant d'enregistrer ;
- **le nom du fichier ne contient pas de point** : cron ignore les fichiers de `/etc/cron.d` dont le
  nom en contient un (ce qui exclut notamment les copies de sauvegarde comme `*.bak` ou
  `*.dpkg-old`). D'où `demo-books-backup`, sans extension.

Vérification :

```bash
cat -A /etc/cron.d/demo-books-backup
```

`cat -A` affiche les caractères invisibles : chaque fin de ligne apparaît sous forme de `$`.
**Résultat attendu** : chaque ligne, y compris celle de la tâche, se termine par `$`.

#### Le lendemain

```bash
journalctl -t backup-demo-books --since today
```

**Résultat attendu** : la ligne `Sauvegarde OK : … (…)` de 3h du matin. Un `sudo ls -l
/opt/backups/demo-books/` montre le nouveau fichier.

### 8. Une copie hors du VPS

Une sauvegarde sur le même serveur protège des erreurs de manipulation et des corruptions, mais pas
d'une **perte du VPS** lui-même (panne, suppression, compromission). La règle : au moins une copie
**ailleurs**. Copie régulièrement le dossier : snapshot de l'hébergeur, `scp` vers ton PC, stockage
objet…

## 7.4 Rollback (revenir à une version précédente)

**Pourquoi c'est simple ici** : toutes les images restent sur GHCR, **taguées par SHA de commit**.
Revenir en arrière, c'est redéployer une image qui existe déjà.

### Méthode recommandée : `git revert` (dans PowerShell sur ton PC)

```powershell
git revert HEAD --no-edit
```

```powershell
git push
```

| Élément | Rôle |
|---|---|
| `git revert HEAD` | Crée un **nouveau commit** qui applique l'inverse du dernier commit |
| `--no-edit` | Garde le message par défaut (`Revert "…"`) sans ouvrir d'éditeur |
| `git push` | Déclenche le workflow, exactement comme un déploiement normal |

**Pourquoi `revert` plutôt que `reset` + `push --force`** :

- l'historique reste **intact et traçable** : on voit le changement *et* son annulation ;
- les clones des autres développeurs restent cohérents. Un `push --force` réécrit l'historique de la
  branche partagée et désynchronise tous ceux qui l'ont déjà récupérée ;
- le retour arrière passe par **le même pipeline** qu'un déploiement : build (rapide grâce au cache),
  déploiement, vérification `curl`.

> 💡 À retenir : sur une branche partagée comme `main`, on **ajoute** des commits, on n'en retire
> jamais.

### Méthode d'urgence, directement sur le VPS (connecté au VPS, `ssh vps`)

**Quand** : pour revenir en quelques secondes, sans attendre la CI.

```bash
cd /opt/apps/demo-books
sudo sed -i 's/^IMAGE_TAG=.*/IMAGE_TAG=<ancien-sha>/' .env
sudo -u deploy docker compose pull && sudo -u deploy docker compose up -d
```

| Élément | Rôle |
|---|---|
| `sed -i 's/^IMAGE_TAG=.*/…/'` | Remplace, dans `.env`, la ligne qui commence par `IMAGE_TAG=` par l'ancien SHA (`-i` : modification sur place) |
| `docker compose pull` | Télécharge les images de cet ancien tag depuis GHCR |
| `docker compose up -d` | Recrée uniquement les conteneurs dont l'image a changé |

`<ancien-sha>` se trouve dans l'historique Git ou dans la liste des runs GitHub Actions.

Les images sont **privées** sur GHCR : le `pull` demande d'être connecté. Pour ce cas d'urgence, crée
un token GitHub *classic* avec seulement le droit `read:packages`, fais `docker login ghcr.io` avec ce
token, puis `docker logout ghcr.io` une fois le pull terminé. Le droit minimal limite les dégâts si le
token fuit, et le `logout` évite de laisser l'identifiant stocké sur le serveur.

Cette méthode est un correctif temporaire : le prochain push sur `main` régénère `.env` et réécrit
`IMAGE_TAG`. Pour un retour arrière durable, fais ensuite le `git revert`.

## 7.5 Ajouter une nouvelle appli plus tard

L'infrastructure (Traefik, Portainer, wildcard DNS, utilisateur `deploy`) est **partagée** : une
nouvelle appli se branche dessus sans la modifier.

1. Dans le repo de la nouvelle appli : un `docker-compose.prod.yml` qui rejoint le réseau `proxy`,
   avec des labels Traefik et des **noms de routers uniques** (préfixe = nom de l'appli). Traefik
   indexe les routers par nom : deux applis avec le même nom de router se partageraient une seule
   définition.
2. Sur le VPS : `/opt/apps/<nouvelle-app>` appartenant à `deploy`.
3. Le même workflow, en changeant `APP_DIR` et `APP_DOMAIN` (ex. `autre.<domaine>`).

Il n'y a rien à toucher dans le DNS (le wildcard `*.<domaine>` pointe déjà vers le VPS) ni dans
Traefik (il découvre les nouveaux conteneurs par leurs labels et leur fournit un certificat).

## 7.6 Scénario de démo pour les stagiaires

Répété en conditions réelles : modif → push → en ligne → revert → push → retiré.

1. **Architecture** : schéma du [README](README.md) : qui parle à qui, et pourquoi seul Traefik est
   exposé.
2. **Local d'abord** : `docker compose up -d --build`, puis le dashboard Traefik sur `localhost:8081`,
   et `http://localhost/api/book`. Le même routage qu'en prod, sur le PC.
3. **Le live** : ajouter `<h1>Ma bibliothèque — v2 🚀</h1>` au-dessus du `<ul>` de
   `book-index.component.html` → commit → push.
4. **Suivre la CI** dans l'onglet Actions : la matrix (deux builds en parallèle), le **cache**
   (≈ 30 s pour l'API, ≈ 1 min pour le front au lieu de plusieurs minutes), les jobs liés par
   `needs`, l'environnement `production`, la validation manuelle si elle est activée.
5. **Portainer** : voir les conteneurs redémarrer avec le nouveau tag, leurs logs, leur terminal.
6. **Dashboard Traefik** : les routers, leur priorité, le middleware `stripprefix`, les certificats.
7. **Rafraîchir le site** (Ctrl+F5, qui ignore le cache du navigateur) : la modif est en ligne, en
   HTTPS, sans aucune commande à la main.
8. **Rollback** : `git revert HEAD --no-edit` → push → le titre disparaît.
9. **Bonus sécurité** : `Test-NetConnection <ip-vps> -Port 5432` renvoie `False`, et on explique
   pourquoi (aucun port publié, la base n'est que sur le réseau `backend`).
10. **Bonus filet de sécurité** : pousser une API qui ne démarre pas → le test `curl` final rend la CI
    rouge → `git revert`. On montre ainsi que le pipeline vérifie le résultat, pas seulement les
    commandes.

## 7.7 Maintenance courante

| Quand | Quoi | Pourquoi |
|---|---|---|
| Automatique | Mises à jour de sécurité Debian (unattended-upgrades) | Les failles connues sont corrigées sans intervention |
| Automatique | Sauvegarde de la base chaque nuit à 3h (7 jours gardés) | Le cron de la section 7.3 |
| Chaque mois | `sudo apt update && sudo apt full-upgrade`, redémarrer si un nouveau noyau est installé | Les mises à jour non-sécurité ; un nouveau noyau n'est utilisé qu'après redémarrage |
| Chaque mois | `cd /opt/infra && docker compose pull && docker compose up -d` (Traefik/Portainer) | L'infra n'est pas déployée par la CI : on la met à jour à la main |
| Chaque mois | `docker system df`, puis `docker image prune -a` si le disque se remplit | Chaque déploiement ajoute des images ; `df` mesure, `prune -a` supprime celles qu'aucun conteneur n'utilise |
| Chaque mois | `journalctl -t backup-demo-books --since "-7 days"` | Confirme que les sauvegardes tournent chaque nuit |
| De temps en temps | Tester une restauration dans `restore_test` | Une sauvegarde n'a de valeur que si elle se restaure |
| De temps en temps | Copier `/opt/backups` hors du VPS | Protège d'une perte du serveur lui-même |
