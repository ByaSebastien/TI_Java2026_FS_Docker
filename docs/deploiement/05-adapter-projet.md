# Étape 5 — Adapter le projet pour la prod

**Objectif** : rendre le projet déployable proprement. Ça veut dire des images Docker légères et
sûres, un routage confié à Traefik, des secrets sortis du code, et deux fichiers compose :

| Fichier | Usage | Images |
|---|---|---|
| `docker-compose.yml` | **local** (ton PC, les stagiaires) | construites localement (`build:`) |
| `docker-compose.prod.yml` | **VPS**, copié par GitHub Actions | téléchargées depuis GHCR (`image:`) |

> ✅ Cette étape se fait **sans VPS** : tout se construit et se teste en local avec Docker Desktop.
> On ne déploie que ce qu'on a vu fonctionner sur sa machine.

### Vue d'ensemble des changements

| # | Changement | Pourquoi |
|---|---|---|
| 1 | Nginx ne fait plus que servir les fichiers Angular | Le routage `/api` est confié à Traefik : un seul proxy, une seule source de vérité |
| 2 | Plus aucun `ports:` sauf Traefik | Docker publie ses ports **en contournant le pare-feu** : une DB publiée serait joignable depuis Internet |
| 3 | Identifiants dans un `.env` | Aucun secret dans le repo |
| 4 | `ddl-auto: update` | `create` **vide la base** à chaque démarrage, donc à chaque déploiement |
| 5 | `postgres:17-alpine` au lieu de `latest` | On choisit quand on change de version majeure ; le volume de données reste compatible |
| 6 | Node 22, `npm ci` | Version de Node maintenue ; `npm ci` = installation reproductible |
| 7 | JRE + utilisateur non-root | Image plus légère, conteneur moins dangereux s'il est compromis |
| 8 | `forward-headers-strategy` | Spring sait qu'il est derrière un proxy HTTPS |
| 9 | Suppression de `@CrossOrigin("*")` | Front et API sur la même origine → CORS inutile |

L'architecture visée, identique en local et en prod :

```
                 navigateur
                     │
                     ▼
              ┌─────────────┐
              │   Traefik   │  seul conteneur exposé
              └──────┬──────┘
        /api/...     │      tout le reste
     (retire /api)   │
        ┌────────────┴────────────┐
        ▼                         ▼
 ┌─────────────┐           ┌─────────────┐
 │ api (Spring)│           │ front (Nginx│
 │    :8080    │           │  + Angular) │
 └──────┬──────┘           └─────────────┘
        ▼
 ┌─────────────┐
 │ db Postgres │  jamais exposée
 └─────────────┘
```

---

## 5.1 Backend

### `bend/Dockerfile`

**Objectif** : produire une image qui contient uniquement ce qu'il faut pour **exécuter** l'API.

**Pourquoi un build multi-stage ?** Pour compiler, il faut Maven et un JDK complet (plusieurs
centaines de Mo). Pour exécuter, un simple JRE suffit. Le multi-stage utilise une première image
(`build`) pour compiler, puis repart d'une image vierge et n'y copie **que le `.jar`**. Tout l'outillage
de compilation reste dans l'étape de build et n'arrive jamais sur le serveur.

```dockerfile
# ---------- Build ----------
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app

# Dépendances d'abord : cette couche est mise en cache tant que le pom.xml ne change pas
COPY pom.xml ./
RUN mvn -B dependency:go-offline

COPY src ./src
RUN mvn -B clean package -DskipTests

# ---------- Runtime ----------
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app

# Utilisateur sans privilèges
RUN addgroup -S spring && adduser -S spring -G spring

COPY --from=build /app/target/*.jar app.jar

USER spring
EXPOSE 8080

# La JVM s'adapte à la mémoire allouée au conteneur
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
```

| Élément | Rôle |
|---|---|
| `FROM maven:3.9-eclipse-temurin-17 AS build` | Image de compilation (Maven + JDK 17), nommée `build` pour pouvoir y faire référence plus bas |
| `COPY pom.xml` puis `dependency:go-offline` | Télécharge toutes les dépendances **avant** de copier le code (voir ci-dessous) |
| `-B` | Mode *batch* : pas d'interaction, logs sans couleurs, adapté à un build automatisé |
| `COPY src` puis `clean package -DskipTests` | Compile et produit le `.jar`. Les tests ne tournent pas ici : l'image doit se construire sans base de données disponible |
| `FROM eclipse-temurin:17-jre-alpine` | Deuxième étape, image finale : un **JRE** (pas de compilateur) sur **Alpine** (distribution Linux de quelques Mo) |
| `addgroup -S` / `adduser -S` | Crée un groupe et un utilisateur **système** `spring`, sans mot de passe ni shell de connexion |
| `COPY --from=build ...` | Récupère uniquement le `.jar` produit à l'étape `build` |
| `USER spring` | Tout ce qui suit, y compris l'application, tourne sous `spring` et non sous `root` |
| `EXPOSE 8080` | Documente le port écouté (n'ouvre rien vers l'extérieur) |
| `-XX:MaxRAMPercentage=75` | La JVM prend au maximum 75 % de la mémoire **allouée au conteneur** pour son tas |

> 💡 **À retenir : l'ordre des `COPY` fait la vitesse des builds.** Docker construit l'image couche
> par couche et réutilise une couche tant que ce qui la précède n'a pas changé. Le `pom.xml` change
> rarement, le code change à chaque commit. En copiant d'abord le `pom.xml` et en téléchargeant les
> dépendances, cette couche lourde reste en cache : un changement de code ne relance que la
> compilation. C'est ce qui rend les builds de la CI (étape 6) rapides.

> 🎓 **Pour les stagiaires : pourquoi non-root ?** Par défaut, un conteneur tourne en `root`. Si
> quelqu'un exploite une faille de l'application, il obtient les droits de l'utilisateur qui la fait
> tourner. Avec `spring`, il ne peut ni installer de paquets ni modifier le système de fichiers de
> l'image : on limite les dégâts possibles.

**Pourquoi `MaxRAMPercentage` ?** La JVM dimensionne sa mémoire en fonction de ce qu'elle voit. En
conteneur, on veut qu'elle se base sur la mémoire du conteneur, et qu'elle laisse de la marge (25 %)
pour ce qui n'est pas le tas : threads, métaspace, buffers réseau. Sur un petit VPS, ça évite que la
JVM réclame plus que ce dont dispose la machine.

### `bend/.dockerignore` (nouveau)

**Objectif** : choisir ce qui est envoyé à Docker au moment du build.

**Pourquoi ?** `docker build ./bend` envoie tout le dossier au moteur Docker (le *contexte de build*).
Sans `.dockerignore`, on enverrait aussi `target/` (anciens builds, parfois lourds) et les fichiers de
l'IDE. Le build serait plus lent, et un `COPY` pourrait embarquer des fichiers qui n'ont rien à faire
dans l'image.

```
target/
.idea/
*.iml
.vscode/
HELP.md
```

| Ligne | Ce qu'on exclut |
|---|---|
| `target/` | Les sorties de compilation locales : l'image recompile tout elle-même |
| `.idea/`, `*.iml` | La configuration d'IntelliJ |
| `.vscode/` | La configuration de VS Code |
| `HELP.md` | Le fichier d'aide généré par Spring Initializr |

### `bend/src/main/resources/application.yml`

**Objectif** : une configuration qui lit tout ce qui dépend de l'environnement dans des variables,
conserve les données entre deux démarrages et fonctionne derrière un proxy.

```yaml
spring:
  datasource:
    url: ${SPRING_DATASOURCE_URL}
    username: ${SPRING_DATASOURCE_USERNAME}
    password: ${SPRING_DATASOURCE_PASSWORD}
    driver-class-name: org.postgresql.Driver
  jpa:
    hibernate:
      ddl-auto: update
    show-sql: false
    properties:
      hibernate:
        format_sql: true
server:
  port: 8080
  forward-headers-strategy: framework
```

| Élément | Rôle |
|---|---|
| `${SPRING_DATASOURCE_...}` | URL, utilisateur et mot de passe viennent des variables d'environnement fournies par le compose. Le même `.jar` tourne en local et en prod, seules les variables changent |
| `ddl-auto: update` | Hibernate crée les tables si elles n'existent pas et ajoute ce qui manque, **sans jamais supprimer de données** |
| `show-sql: false` | Pas de requêtes SQL dans les logs de prod (bruit inutile) |
| `forward-headers-strategy: framework` | Spring lit les en-têtes `X-Forwarded-Proto` / `X-Forwarded-For` envoyés par Traefik |

**`create` ou `update` ?** Avec `create`, Hibernate **supprime et recrée** toutes les tables à chaque
démarrage de l'application. En développement, c'est pratique pour repartir de zéro. En prod, chaque
déploiement redémarre l'API : toutes les données saisies disparaîtraient. `update` garde les tables et
leur contenu.

Le `DataInitializer` du projet s'articule parfaitement avec ce choix :

```java
if(bookRepository.count() == 0) {
```

Il n'insère les 3 livres de démo que si la table est vide, c'est-à-dire **au tout premier démarrage**.
Aux démarrages suivants, la table contient déjà des livres : il ne fait rien.

**Pourquoi `forward-headers-strategy` ?** En prod, le navigateur parle en HTTPS à Traefik, et Traefik
parle en HTTP simple à l'API. Sans cette option, Spring croit recevoir une requête HTTP et générerait
des URLs (redirections, liens) en `http://`. Traefik indique le protocole et l'IP d'origine dans les
en-têtes `X-Forwarded-*` ; avec cette option, Spring les utilise.

> 💡 **Pour aller plus loin** : l'approche la plus rigoureuse est **Flyway**, avec des scripts SQL
> versionnés et `ddl-auto: validate` (Hibernate vérifie le schéma mais ne le modifie plus). C'est un
> excellent sujet de démo à part entière.

### `BookController.java`

**Objectif** : retirer l'annotation `@CrossOrigin("*")` et son import
(`org.springframework.web.bind.annotation.CrossOrigin`).

Le contrôleur devient :

```java
package be.bstorm.bend.controllers;

import be.bstorm.bend.entities.Book;
import be.bstorm.bend.repositories.BookRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping("/book")
public class BookController {

    private final BookRepository bookRepository;

    @GetMapping
    public ResponseEntity<List<Book>> findAll() {
        System.out.println("V2");
        return ResponseEntity.ok(bookRepository.findAll());
    }
}
```

**Pourquoi ?** CORS est une protection du navigateur : il bloque les appels d'une page vers une
**autre origine** (autre domaine, port ou protocole), sauf si le serveur l'autorise. Ici, le front est
servi sur `https://<domaine>/` et appelle l'API sur `https://<domaine>/api/...` (le service Angular
appelle `'/api/book'`, une URL relative). C'est la **même origine** : CORS ne s'applique pas.
`@CrossOrigin("*")` autoriserait n'importe quel site à appeler l'API depuis le navigateur de tes
visiteurs ; on ne garde pas une ouverture dont on n'a pas besoin.

### Tester le build backend

**Objectif** : vérifier que l'image se construit et que l'application ne tourne pas en `root`.

Dans PowerShell sur ton PC, à la racine du projet :

```powershell
docker build -t demo-api-test ./bend
```

```powershell
docker run --rm --entrypoint whoami demo-api-test
```

| Élément | Rôle |
|---|---|
| `-t demo-api-test` | Donne un nom (*tag*) à l'image de test |
| `./bend` | Le contexte de build : le dossier qui contient le `Dockerfile` |
| `--rm` | Supprime le conteneur dès qu'il s'arrête |
| `--entrypoint whoami` | Remplace le lancement de Java par la commande `whoami`, qui affiche l'utilisateur courant |

**Résultat attendu** : le build se termine sans erreur et `whoami` affiche **`spring`**.

> Relance le build une deuxième fois sans rien modifier : il se termine en quelques secondes, toutes
> les étapes affichent `CACHED`. C'est le cache de couches en action.

---

## 5.2 Frontend

### `fend/nginx/nginx.conf`

**Objectif** : Nginx ne fait plus qu'une chose, servir les fichiers statiques d'Angular, et il le fait
bien (routing Angular, compression, cache).

**Pourquoi ?** Le routage `/api` vers Spring est confié à Traefik, qui est déjà devant toutes les
applis du VPS. Garder un deuxième proxy dans Nginx ferait deux endroits à maintenir pour la même
règle. Chaque composant a désormais un seul rôle.

```nginx
events {}

http {
    include       /etc/nginx/mime.types;
    sendfile      on;
    server_tokens off;

    gzip on;
    gzip_types text/css application/javascript application/json image/svg+xml;

    server {
        listen 80;
        root   /usr/share/nginx/html;
        index  index.html;

        # Routing Angular : toute URL inconnue renvoie index.html
        location / {
            try_files $uri $uri/ /index.html;
        }

        # index.html jamais en cache (pour voir les nouvelles versions tout de suite)
        location = /index.html {
            add_header Cache-Control "no-cache";
        }

        # Fichiers JS/CSS hashés par Angular : cache long
        location ~* \.(?:js|css|woff2?|png|jpg|svg|ico)$ {
            expires 1y;
            add_header Cache-Control "public, immutable";
        }
    }
}
```

| Élément | Rôle |
|---|---|
| `include mime.types` | Envoie le bon `Content-Type` (le navigateur sait que `.js` est du JavaScript) |
| `sendfile on` | Le noyau envoie les fichiers directement, sans copie intermédiaire : plus efficace |
| `server_tokens off` | N'affiche pas la version de Nginx dans les en-têtes et les pages d'erreur |
| `gzip on` + `gzip_types` | Compresse le texte (CSS, JS, JSON, SVG) : souvent 3 à 5 fois moins de données à transférer |
| `listen 80` | Port interne au conteneur ; c'est Traefik qui viendra le chercher |
| `try_files $uri $uri/ /index.html` | Sert le fichier demandé s'il existe, sinon renvoie `index.html` |
| `location = /index.html` + `no-cache` | Le navigateur revalide `index.html` à chaque visite |
| `location ~* \.(js|css|...)$` + `immutable` | Les fichiers statiques sont gardés en cache un an sans revalidation |

**Pourquoi `try_files` ?** Angular est une *Single Page Application* : il n'existe qu'un seul fichier
HTML, et c'est Angular qui gère les URLs dans le navigateur. Si l'utilisateur recharge la page sur
`/books/3`, Nginx ne trouve aucun fichier de ce nom ; il renvoie alors `index.html`, Angular démarre et
affiche la bonne page.

> 💡 **À retenir : la stratégie de cache.** Au build, Angular ajoute une empreinte au nom des fichiers
> (`main-5XK2J3QF.js`). Si le contenu change, le nom change. On peut donc mettre ces fichiers en cache
> pour un an : une nouvelle version aura de toute façon un nouveau nom. Seul `index.html` garde
> toujours le même nom et c'est lui qui référence les fichiers hashés : en `no-cache`, le navigateur le
> revérifie à chaque visite et découvre immédiatement les nouveaux noms après un déploiement.

### `fend/Dockerfile`

**Objectif** : compiler Angular avec Node, puis ne livrer que les fichiers produits, servis par Nginx.

Même principe multi-stage que pour le backend : Node et `node_modules` (des centaines de Mo) restent
dans l'étape de build, l'image finale ne contient que Nginx et quelques fichiers statiques.

```dockerfile
# ---------- Build ----------
FROM node:22-alpine AS build
WORKDIR /app

COPY package*.json ./
RUN npm ci

COPY . .
RUN npm run build

# ---------- Runtime ----------
FROM nginx:stable-alpine

COPY nginx/nginx.conf /etc/nginx/nginx.conf
COPY --from=build /app/dist/fend/browser /usr/share/nginx/html

EXPOSE 80
```

| Élément | Rôle |
|---|---|
| `node:22-alpine` | Node 22 sur Alpine. Angular 19 supporte Node 18.19+, 20 et 22 : on prend la plus récente supportée |
| `COPY package*.json` puis `npm ci` | Même logique de cache que pour Maven : les dépendances ne sont réinstallées que si `package.json` ou `package-lock.json` change |
| `npm ci` | Installe **exactement** les versions du `package-lock.json`, sans le modifier, en partant d'un `node_modules` vide |
| `COPY . .` puis `npm run build` | Copie le code et lance `ng build` |
| `nginx:stable-alpine` | Image finale : Nginx sur Alpine |
| `COPY nginx/nginx.conf ...` | Remplace la configuration par défaut de Nginx par la nôtre |
| `COPY --from=build /app/dist/fend/browser ...` | Récupère les fichiers compilés (`outputPath: dist/fend` dans `angular.json`, sous-dossier `browser`) |

> 🎓 **Pour les stagiaires : `npm ci` ou `npm install` ?** `npm install` peut résoudre des versions
> plus récentes que celles du lock et réécrire `package-lock.json`. `npm ci` est fait pour les builds
> automatisés : même lock = même `node_modules`, sur ton PC comme dans la CI.

**`ng build` est déjà en production.** `npm run build` lance `ng build`, et dans `angular.json` la
cible `build` a `defaultConfiguration: production`. Le code est donc minifié, optimisé et les noms de
fichiers sont hashés sans option supplémentaire. L'ancienne option `--prod` n'existe plus depuis
Angular 14.

### `fend/.dockerignore`

**Objectif** : ne pas envoyer au build les sorties de compilation locales. On ajoute à la fin du
fichier existant les lignes `/dist` et `/.angular`. Le fichier complet :

```
.git
.editorconfig
/.vscode/*
/node_modules
/e2e
/docs
.gitignore
*.zip
/dist
/.angular
```

| Ligne ajoutée | Ce qu'on exclut |
|---|---|
| `/dist` | Un éventuel build local : l'image produit le sien |
| `/.angular` | Le cache de compilation d'Angular sur ton PC |

`/node_modules` était déjà exclu : c'est important, car `npm ci` doit construire ses propres
dépendances, pour Linux, dans l'image.

### Tester le build frontend

**Objectif** : vérifier que l'image se construit et que la configuration Nginx est valide.

Dans PowerShell sur ton PC :

```powershell
docker build -t demo-front-test ./fend
```

```powershell
docker run --rm demo-front-test nginx -t
```

`nginx -t` lit la configuration et la vérifie sans démarrer le serveur.

**Résultat attendu** : `syntax is ok` et `test is successful`. Les lignes
`10-listen-on-ipv6-by-default.sh` affichées au-dessus viennent du script de démarrage de l'image
officielle ; elles concernent son fichier `default.conf`, que notre `nginx.conf` n'utilise pas.

---

## 5.3 `.env`, `.env.example` et `.gitignore`

**Objectif** : sortir les identifiants du code, tout en documentant les variables nécessaires.

**Pourquoi ?** Tout ce qui est commité reste dans l'historique Git, même si on le supprime plus tard.
Les mots de passe ne doivent donc **jamais** entrer dans le repo. Docker Compose lit automatiquement
un fichier `.env` placé à côté du compose et remplace les `${VARIABLE}` par leur valeur.

On utilise trois fichiers :

| Fichier | Versionné ? | Rôle |
|---|---|---|
| `.env.example` | ✅ oui | Modèle : liste les variables attendues, avec des valeurs factices |
| `.env` | ❌ jamais | Les vraies valeurs, sur chaque machine |
| `.gitignore` | ✅ oui | Dit à Git d'ignorer `.env` |

`.env.example`, à la racine du projet :

```dotenv
# Base de données
POSTGRES_DB=demo-books
POSTGRES_USER=demo
POSTGRES_PASSWORD=change-me

# Prod uniquement (générés par GitHub Actions sur le VPS)
APP_DOMAIN=demo.mondomaine.be
IMAGE_PREFIX=ghcr.io/byasebastien/ti_java2026_fs_docker
IMAGE_TAG=latest
```

| Variable | Utilisée par |
|---|---|
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD` | Postgres (création de la base au premier démarrage) et l'API (connexion) |
| `APP_DOMAIN` | Les règles Traefik de prod (`Host(...)`) |
| `IMAGE_PREFIX`, `IMAGE_TAG` | Le compose de prod, pour savoir quelles images télécharger depuis GHCR |

Crée ensuite ton `.env` local en copiant `.env.example` (les valeurs d'exemple conviennent pour le
local), puis le `.gitignore` à la racine :

```
.env
```

> 💡 **À retenir** : un nouveau venu clone le repo, copie `.env.example` en `.env`, et sait
> immédiatement quelles variables remplir. Sur le VPS, c'est GitHub Actions qui générera le `.env`
> à partir des *secrets* du repo (étape 6).

---

## 5.4 `docker-compose.yml` — local, avec Traefik

**Objectif** : lancer toute l'appli sur ton PC avec **exactement le même routage** qu'en prod.

**Pourquoi un Traefik local ?** Nginx ne route plus `/api` : c'est le rôle de Traefik. Sur le VPS,
Traefik tourne déjà dans `/opt/infra` (étape [04](04-infra-traefik-portainer.md)) et
`docker-compose.prod.yml` s'y branche via le réseau `proxy`. Ce fichier-ci, lui, ne va **jamais** sur
le VPS : il sert uniquement en local, où aucun Traefik n'existe. On en embarque donc un, en HTTP
simple. Bonus pédagogique : les stagiaires voient l'architecture réelle tourner sur leur machine, avec
le dashboard Traefik en prime.

```yaml
services:
  traefik:
    image: traefik:v3.6
    command:
      - --providers.docker=true
      - --providers.docker.exposedbydefault=false
      - --entrypoints.web.address=:80
      - --api.insecure=true            # dashboard sur :8081, OK en local uniquement !
    ports:
      - "80:80"
      - "8081:8080"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock:ro

  db:
    image: postgres:17-alpine
    environment:
      POSTGRES_DB: ${POSTGRES_DB}
      POSTGRES_USER: ${POSTGRES_USER}
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD}
    volumes:
      - postgres-data:/var/lib/postgresql/data
    ports:
      - "127.0.0.1:5432:5432"          # accessible depuis TON PC (DBeaver…), pas du réseau
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U $${POSTGRES_USER} -d $${POSTGRES_DB}"]
      interval: 10s
      timeout: 5s
      retries: 5
      start_period: 15s

  api:
    build: ./bend
    environment:
      SPRING_DATASOURCE_URL: jdbc:postgresql://db:5432/${POSTGRES_DB}
      SPRING_DATASOURCE_USERNAME: ${POSTGRES_USER}
      SPRING_DATASOURCE_PASSWORD: ${POSTGRES_PASSWORD}
    depends_on:
      db:
        condition: service_healthy
    labels:
      - traefik.enable=true
      - traefik.http.routers.api.rule=Host(`localhost`) && PathPrefix(`/api`)
      - traefik.http.routers.api.entrypoints=web
      - traefik.http.routers.api.middlewares=api-strip
      - traefik.http.middlewares.api-strip.stripprefix.prefixes=/api
      - traefik.http.services.api.loadbalancer.server.port=8080

  front:
    build: ./fend
    labels:
      - traefik.enable=true
      - traefik.http.routers.front.rule=Host(`localhost`)
      - traefik.http.routers.front.entrypoints=web
      - traefik.http.services.front.loadbalancer.server.port=80

volumes:
  postgres-data:
```

**Service `traefik`**

| Élément | Rôle |
|---|---|
| `--providers.docker=true` | Traefik découvre les conteneurs en interrogeant Docker |
| `--providers.docker.exposedbydefault=false` | Seuls les conteneurs avec `traefik.enable=true` sont exposés |
| `--entrypoints.web.address=:80` | Un point d'entrée nommé `web`, en HTTP sur le port 80 |
| `--api.insecure=true` | Dashboard sans authentification sur le port 8080 du conteneur : acceptable uniquement en local |
| `"80:80"`, `"8081:8080"` | Publie l'appli sur `localhost:80` et le dashboard sur `localhost:8081` |
| `docker.sock:ro` | Accès en lecture seule à Docker, pour lire les labels des autres conteneurs |

**Service `db`**

| Élément | Rôle |
|---|---|
| `postgres:17-alpine` | Version majeure fixée : une montée de version se décide, elle ne se subit pas |
| `${POSTGRES_...}` | Valeurs lues dans `.env` |
| `postgres-data:/var/lib/postgresql/data` | Volume nommé : les données survivent à la suppression du conteneur |
| `"127.0.0.1:5432:5432"` | Port publié **sur la boucle locale uniquement** : DBeaver sur ton PC y accède, les autres machines du réseau non |
| `healthcheck` + `pg_isready` | Docker teste toutes les 10 s si Postgres accepte les connexions |

> `$${POSTGRES_USER}` (double `$`) : le `$` est échappé pour que la variable soit lue **dans le
> conteneur** au moment du healthcheck, et non remplacée par Compose au lancement.

**Service `api`**

| Élément | Rôle |
|---|---|
| `build: ./bend` | Construit l'image à partir de `bend/Dockerfile` |
| `jdbc:postgresql://db:5432/...` | `db` est le nom du service : Docker le résout en adresse IP sur le réseau du projet |
| `depends_on` + `service_healthy` | L'API ne démarre que lorsque Postgres est **prêt**, pas seulement lancé |
| `traefik.http.routers.api.rule` | Ce router capte les requêtes `localhost` dont le chemin commence par `/api` |
| `...middlewares=api-strip` + `stripprefix.prefixes=/api` | Retire `/api` avant de transmettre : `/api/book` arrive à Spring sous la forme `/book` |
| `loadbalancer.server.port=8080` | Le port du conteneur vers lequel Traefik envoie le trafic |

**Service `front`** : un router qui capte tout le reste de `localhost` et l'envoie sur le port 80 de
Nginx.

> 💡 **À retenir : comment Traefik choisit le bon router.** Une requête vers `/api/book` correspond
> aux deux règles : `Host(localhost)` et `Host(localhost) && PathPrefix(/api)`. Par défaut, Traefik
> donne la priorité à la règle **la plus longue**, donc la plus précise. Les requêtes `/api/...` vont
> à l'API, tout le reste au front, sans aucune configuration de priorité.

> 🎓 **Pour les stagiaires : pourquoi `StripPrefix` ?** Le préfixe `/api` sert uniquement à aiguiller
> la requête. Le contrôleur Spring est mappé sur `/book` et n'a pas à savoir qu'il est publié sous
> `/api`. Le middleware retire le préfixe au passage : le backend reste indépendant de son URL publique.

### Lancer et tester en local

**Prérequis** : le port 80 de ton PC doit être libre (aucun autre serveur web, IIS par exemple, ne
doit l'occuper), Docker Desktop doit être démarré, et le `.env` doit exister à la racine.

Dans PowerShell sur ton PC, à la racine du projet, on part d'un environnement vierge :

```powershell
docker compose down -v
```

| Élément | Rôle |
|---|---|
| `down` | Arrête et supprime les conteneurs et le réseau du projet |
| `-v` | Supprime aussi les **volumes** : la base repart de zéro |

**Pourquoi repartir de zéro ?** Postgres ne lit `POSTGRES_DB`, `POSTGRES_USER` et `POSTGRES_PASSWORD`
qu'à l'initialisation d'un volume **vide**. Le volume de l'ancienne configuration a été créé avec
d'autres identifiants et une autre version de Postgres ; en le supprimant, la base est initialisée
avec les valeurs du `.env` et la version 17.

Puis on construit et on démarre tout :

```powershell
docker compose up -d --build
```

| Élément | Rôle |
|---|---|
| `up` | Crée et démarre tous les services |
| `-d` | En arrière-plan (*detached*) : le terminal reste libre |
| `--build` | Reconstruit les images `api` et `front` pour qu'elles intègrent les dernières modifications |

Ouvre ensuite ces trois adresses dans ton navigateur. Tape l'URL **complète avec `http://`** : les
navigateurs récents essaient HTTPS par défaut, et en local on n'a que du HTTP.

| URL | Ce que tu dois voir |
|---|---|
| `http://localhost` | L'appli Angular, avec la liste des 3 livres |
| `http://localhost/api/book` | Le JSON de l'API : Traefik a retiré `/api`, Spring a reçu `/book` |
| `http://localhost:8081` | Le dashboard Traefik local, avec les routers `api` et `front` : à montrer aux stagiaires ! |

Puis vérifie l'état des conteneurs :

```powershell
docker compose ps
```

**Résultat attendu** : **4 services** (`traefik`, `db`, `api`, `front`) à l'état `Up`, `db` marqué
`(healthy)`. Dans la colonne des ports :
- `traefik` publie `80` et `8081` ;
- `db` publie `127.0.0.1:5432` ;
- `api` et `front` n'ont **aucun** port publié : on ne les joint qu'à travers Traefik.

### Tester la persistance

**Objectif** : prouver que les données survivent à un redémarrage complet, comme lors d'un
déploiement.

**Pourquoi un livre ajouté à la main ?** Si la base était vidée au démarrage, le `DataInitializer`
remettrait les 3 mêmes livres : la liste paraîtrait identique. On ajoute donc un 4ᵉ livre que seul la
persistance peut conserver.

Dans PowerShell sur ton PC :

```powershell
docker compose exec db psql -U demo -d demo-books -c "INSERT INTO book (id, title) VALUES (1000, 'Livre de test persistance');"
```

| Élément | Rôle |
|---|---|
| `docker compose exec db` | Exécute une commande dans le conteneur `db` déjà démarré |
| `psql -U demo -d demo-books` | Client Postgres, avec l'utilisateur et la base du `.env` |
| `-c "INSERT ..."` | Exécute la requête et rend la main |

**Pourquoi un `id` explicite ?** Dans l'entité `Book`, l'id est annoté `@Id @GeneratedValue` sans
stratégie. Par défaut, c'est **Hibernate** qui calcule l'id, à partir d'une séquence (`book_seq`)
qu'il interroge avant chaque insertion : la colonne `id` n'a pas de valeur par défaut en base. En SQL
direct, on fournit donc l'id nous-mêmes. On prend `1000` pour rester loin des ids qu'Hibernate
générera.

> 🎓 **Pour les stagiaires** : avec `@GeneratedValue(strategy = GenerationType.IDENTITY)`, c'est la
> **base** qui générerait l'id (colonne auto-incrémentée), et un `INSERT` sans id fonctionnerait.
> Bon sujet de discussion : qui est responsable de générer les identifiants, l'ORM ou la base ?

On arrête tout, **sans** `-v` cette fois, pour garder le volume :

```powershell
docker compose down
```

Puis on redémarre :

```powershell
docker compose up -d
```

**Résultat attendu** : `http://localhost/api/book` affiche **4 livres**, dont l'id 1000. Les
conteneurs ont été supprimés et recréés, mais le volume `postgres-data` a conservé les données, et
`ddl-auto: update` n'a rien effacé.

---

## 5.5 `docker-compose.prod.yml` — pour le VPS

**Objectif** : décrire l'appli telle qu'elle tournera sur le serveur, branchée sur le Traefik de
l'infra.

Ce fichier sera copié par GitHub Actions dans `/opt/apps/demo-books/docker-compose.yml` sur le VPS
(étape [06](06-github-actions.md)).

```yaml
# Déployé dans /opt/apps/demo-books/docker-compose.yml par GitHub Actions.
# Variables lues dans /opt/apps/demo-books/.env (généré par le workflow).

services:
  db:
    image: postgres:17-alpine
    restart: unless-stopped
    environment:
      POSTGRES_DB: ${POSTGRES_DB}
      POSTGRES_USER: ${POSTGRES_USER}
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD}
    volumes:
      - postgres-data:/var/lib/postgresql/data
    networks:
      - backend
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U $${POSTGRES_USER} -d $${POSTGRES_DB}"]
      interval: 10s
      timeout: 5s
      retries: 5
      start_period: 15s

  api:
    image: ${IMAGE_PREFIX}/api:${IMAGE_TAG}
    restart: unless-stopped
    environment:
      SPRING_DATASOURCE_URL: jdbc:postgresql://db:5432/${POSTGRES_DB}
      SPRING_DATASOURCE_USERNAME: ${POSTGRES_USER}
      SPRING_DATASOURCE_PASSWORD: ${POSTGRES_PASSWORD}
    depends_on:
      db:
        condition: service_healthy
    networks:
      - backend        # pour parler à la DB
      - proxy          # pour être joint par Traefik
    labels:
      - traefik.enable=true
      - traefik.docker.network=proxy
      - traefik.http.routers.demo-books-api.rule=Host(`${APP_DOMAIN}`) && PathPrefix(`/api`)
      - traefik.http.routers.demo-books-api.entrypoints=websecure
      - traefik.http.routers.demo-books-api.middlewares=demo-books-api-strip
      - traefik.http.middlewares.demo-books-api-strip.stripprefix.prefixes=/api
      - traefik.http.services.demo-books-api.loadbalancer.server.port=8080

  front:
    image: ${IMAGE_PREFIX}/front:${IMAGE_TAG}
    restart: unless-stopped
    networks:
      - proxy
    labels:
      - traefik.enable=true
      - traefik.http.routers.demo-books-front.rule=Host(`${APP_DOMAIN}`)
      - traefik.http.routers.demo-books-front.entrypoints=websecure
      - traefik.http.services.demo-books-front.loadbalancer.server.port=80

networks:
  backend: {}          # privé à cette appli
  proxy:
    external: true     # créé à l'étape 4, partagé avec Traefik

volumes:
  postgres-data:
```

### Local vs prod : les différences à faire remarquer

| Point | `docker-compose.yml` (local) | `docker-compose.prod.yml` (VPS) | Pourquoi |
|---|---|---|---|
| Images | `build: ./bend`, `build: ./fend` | `image: ${IMAGE_PREFIX}/...:${IMAGE_TAG}` | **Le VPS ne compile rien** : il télécharge les images construites par la CI. Le tag identifie précisément la version déployée |
| Traefik | Inclus dans le fichier | Absent | En prod, on utilise le Traefik partagé de `/opt/infra` |
| Ports publiés | Traefik (`80`, `8081`) et DB (`127.0.0.1:5432`) | **Aucun** | Tout passe par Traefik ; la DB n'est jamais exposée |
| Réseaux | Réseau par défaut du projet | `backend` + `proxy` | Isolation de la DB (voir ci-dessous) |
| Point d'entrée | `web` (HTTP) | `websecure` (HTTPS) | En prod, Traefik sert l'appli en HTTPS avec un certificat Let's Encrypt |
| Règle `Host` | `localhost` | `${APP_DOMAIN}` | Le domaine vient du `.env` généré sur le VPS |
| Noms de routers | `api`, `front` | `demo-books-api`, `demo-books-front` | Ils doivent être **uniques sur tout le VPS** |
| Redémarrage | Non défini | `restart: unless-stopped` | L'appli revient toute seule après un reboot ou un crash |

**Les réseaux `backend` et `proxy`**

```
       réseau proxy (partagé)               réseau backend (privé)
  ┌───────────────────────────────┐     ┌───────────────────────┐
  │  Traefik     front     api ───┼─────┼── api        db       │
  └───────────────────────────────┘     └───────────────────────┘
```

- `proxy` est créé une fois pour toutes à l'étape [04](04-infra-traefik-portainer.md) (`external: true` :
  Compose l'utilise mais ne le crée pas). Traefik y est branché : il peut joindre `front` et `api`.
- `backend` est créé par ce compose et n'appartient qu'à cette appli. Seuls `api` et `db` y sont.
- `db` n'est **que** sur `backend` : ni Traefik ni les autres applis du VPS ne peuvent la joindre.
- `api` est sur les deux réseaux, d'où `traefik.docker.network=proxy` : ce label indique à Traefik par
  quel réseau joindre le conteneur.

**Pourquoi des noms de routers uniques ?** Traefik lit les labels de **tous** les conteneurs du VPS.
Si deux applis déclaraient chacune un router `api`, leurs définitions entreraient en conflit. Le
préfixe `demo-books-` garantit que chaque appli a ses propres routers et middlewares.

**`restart: unless-stopped`** : Docker redémarre le conteneur s'il s'arrête ou si le serveur
redémarre, sauf si on l'a arrêté volontairement (`docker compose stop`).

### Vérifier la syntaxe du compose de prod

**Objectif** : s'assurer que le fichier est valide avant qu'il parte sur le VPS. On ne le lance pas en
local (il attend le réseau `proxy` et des images GHCR), mais Compose peut le valider en utilisant le
`.env` local.

Dans PowerShell sur ton PC :

```powershell
docker compose -f docker-compose.prod.yml config --quiet
```

| Élément | Rôle |
|---|---|
| `-f docker-compose.prod.yml` | Utilise ce fichier au lieu de `docker-compose.yml` |
| `config` | Lit le fichier, remplace les variables et vérifie la structure |
| `--quiet` | N'affiche rien si tout est valide (sans cette option, le fichier résolu serait affiché) |

**Résultat attendu** : aucune sortie = fichier valide.

---

## 5.6 Commiter et pousser l'étape

**Objectif** : enregistrer l'adaptation du projet dans Git et la publier sur GitHub.

Dans PowerShell sur ton PC, à la racine du projet, ajoute les fichiers de cette étape :

```powershell
git add bend/Dockerfile bend/.dockerignore bend/src/main/resources/application.yml bend/src/main/java/be/bstorm/bend/controllers/BookController.java fend/Dockerfile fend/.dockerignore fend/nginx/nginx.conf .env.example .gitignore docker-compose.yml docker-compose.prod.yml
```

Vérifie ce qui va partir :

```powershell
git status
```

**Résultat attendu** : les fichiers ci-dessus apparaissent dans « Changes to be committed », et
**`.env` n'apparaît nulle part**, ni dans les fichiers ajoutés ni dans les fichiers non suivis : le
`.gitignore` fait son travail.

```powershell
git commit -m "Prépare le projet pour la prod : images optimisées, routage Traefik, compose prod"
```

```powershell
git push
```

> La CI/CD n'existe pas encore (elle arrive à l'étape [06](06-github-actions.md)) : ce push ne
> déclenche rien, il met simplement le code à jour sur GitHub.

---

## ✅ Checklist

- [ ] `docker build` du backend OK, `whoami` affiche `spring`
- [ ] `docker build` du front OK, `nginx -t` affiche `test is successful`
- [ ] `docker compose up -d --build` fonctionne en local (4 services)
- [ ] `http://localhost`, `http://localhost/api/book` et `http://localhost:8081` répondent
- [ ] Le livre ajouté en SQL (id 1000) est toujours là après `docker compose down` / `up -d`
- [ ] `docker compose -f docker-compose.prod.yml config --quiet` ne dit rien
- [ ] `.env` ignoré par Git, `.env.example` commité
- [ ] `docker-compose.prod.yml` présent à la racine
- [ ] Commit + push sur `main`

➡️ Étape suivante : [06 — GitHub Actions](06-github-actions.md)
