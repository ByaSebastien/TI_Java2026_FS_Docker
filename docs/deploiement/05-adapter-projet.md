# Étape 5 — Adapter le projet pour la prod

**Objectif** : des images propres et sûres, un routage confié à Traefik, et deux fichiers compose :

| Fichier | Usage | Images |
|---|---|---|
| `docker-compose.yml` | **local** (ton PC, les stagiaires) | construites localement (`build:`) |
| `docker-compose.prod.yml` | **VPS**, copié par GitHub Actions | téléchargées depuis GHCR (`image:`) |

> ✅ Cette étape se fait **sans VPS** : tout se teste en local avec Docker Desktop.

Ce qui change et pourquoi :

| # | Changement | Pourquoi |
|---|---|---|
| 1 | Nginx ne fait plus que servir les fichiers Angular | Le routage `/api` passe à Traefik (un seul proxy) |
| 2 | Plus aucun `ports:` sauf Traefik | Docker contourne le pare-feu : la DB serait sur Internet |
| 3 | Identifiants dans un `.env` | Pas de secrets dans le repo |
| 4 | `ddl-auto: update` | `create` **vide la base** à chaque redémarrage/déploiement |
| 5 | `postgres:17-alpine` au lieu de `latest` | Une montée de version majeure non voulue peut casser le volume |
| 6 | Node 22, `npm ci` | Node 18 est en fin de vie ; `npm ci` = install reproductible |
| 7 | JRE + utilisateur non-root | Image plus légère, conteneur moins dangereux s'il est compromis |
| 8 | `forward-headers-strategy` | Spring sait qu'il est derrière un proxy HTTPS |
| 9 | Suppression de `@CrossOrigin("*")` | Front et API sur la même origine → CORS inutile |

---

## 5.1 Backend

### `bend/Dockerfile`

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

### `bend/.dockerignore` (nouveau)

```
target/
.idea/
*.iml
.vscode/
HELP.md
```

### `bend/src/main/resources/application.yml`

```yaml
spring:
  datasource:
    url: ${SPRING_DATASOURCE_URL}
    username: ${SPRING_DATASOURCE_USERNAME}
    password: ${SPRING_DATASOURCE_PASSWORD}
    driver-class-name: org.postgresql.Driver
  jpa:
    hibernate:
      ddl-auto: update          # était "create" : la base était vidée à chaque démarrage
    show-sql: false
    properties:
      hibernate:
        format_sql: true
server:
  port: 8080
  forward-headers-strategy: framework   # lit X-Forwarded-Proto/For envoyés par Traefik
```

> Ton `DataInitializer` vérifie déjà `bookRepository.count() == 0` : avec `update`, il n'insère
> les livres qu'au tout premier démarrage. 👍
>
> 💡 Plus pro encore (pour plus tard) : **Flyway** avec des scripts SQL versionnés et
> `ddl-auto: validate`. C'est un excellent sujet de démo à part entière.

### `BookController.java`

Supprime l'annotation `@CrossOrigin("*")` et son import.

### Tester le build backend

```powershell
docker build -t demo-api-test ./bend
```

```powershell
docker run --rm --entrypoint whoami demo-api-test
```

Attendu : le build se termine sans erreur et `whoami` affiche **`spring`** (pas `root`).

---

## 5.2 Frontend

### `fend/nginx/nginx.conf`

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

Le bloc `location /api/` a disparu : c'est Traefik qui s'en charge maintenant.

### `fend/Dockerfile`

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

> Node 22 et pas 24 : Angular 19 supporte Node 18.19+, 20 et 22, pas encore 24.

### `fend/.dockerignore` — ajoute ces lignes

```
/dist
/.angular
```

> `ng build` est déjà en mode production (`defaultConfiguration: production` dans `angular.json`) :
> l'ancien `--prod` était inutile (et obsolète depuis Angular 14).

### Tester le build frontend

```powershell
docker build -t demo-front-test ./fend
```

```powershell
docker run --rm demo-front-test nginx -t
```

Attendu : `syntax is ok` / `test is successful`. Les lignes `10-listen-on-ipv6-by-default.sh`
au-dessus viennent du script de démarrage de l'image et concernent `default.conf`, que notre
`nginx.conf` n'utilise pas : à ignorer.

---

## 5.3 `.env.example` (à la racine, **versionné**)

Sert de modèle ; le vrai `.env` n'est **jamais** commité.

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

Crée aussi un `.env` local (copie de `.env.example`) et ajoute à la racine un `.gitignore` :

```
.env
```

---

## 5.4 `docker-compose.yml` — local, avec Traefik aussi

On met un Traefik **local** (HTTP seulement) pour avoir **exactement le même routage** qu'en prod.
Les stagiaires voient ainsi l'architecture réelle sur leur machine.

> **« Je dois remettre Traefik ? Il est déjà sur le VPS ! »** — Ce fichier ne va **jamais** sur le
> VPS. Sur le serveur, `docker-compose.prod.yml` n'a pas de Traefik : il se branche sur celui de
> `/opt/infra` via le réseau `proxy`. Mais sur ton PC il n'y a pas de Traefik, et Nginx ne route plus
> `/api` : sans Traefik local, la page s'afficherait mais la liste des livres resterait vide.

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

> `$${POSTGRES_USER}` (double `$`) : le `$` est échappé pour que la variable soit lue **dans le
> conteneur** au moment du healthcheck, et non par Compose.

### Tester en local

```powershell
docker compose down -v
```

```powershell
docker compose up -d --build
```

- `http://localhost` → l'appli Angular, avec la liste des livres
- `http://localhost/api/book` → le JSON de l'API (Traefik a retiré `/api` → Spring reçoit `/book`)
- `http://localhost:8081` → le dashboard Traefik local : montre-le aux stagiaires !

> `down -v` supprime l'ancien volume Postgres (créé avec `postgres:latest` et d'autres identifiants).
> Le port 80 doit être libre sur ton PC (IIS, Skype ou un autre serveur web peuvent l'occuper).

Vérifie avec `docker compose ps` : **4 services** (`traefik`, `db`, `api`, `front`), seul `traefik`
publie `80` et `8081`, `db` publie `127.0.0.1:5432`, `api` et `front` n'ont **aucun** port publié.

> ⚠️ **Firefox** peut transformer `localhost` en `https://localhost` (« aucun service sur le port
> 443 »). Tape l'URL complète avec **`http://`**, ou teste dans Edge/Chrome.

### Tester la persistance (le test qui compte)

Avec `ddl-auto: create`, la base est vidée à chaque démarrage puis le `DataInitializer` remet les
3 mêmes livres : **impossible de voir la différence** en regardant juste la liste. On ajoute donc un
livre à la main :

```powershell
docker compose exec db psql -U demo -d demo-books -c "INSERT INTO book (id, title) VALUES (1000, 'Livre de test persistance');"
```

> L'`id` est obligatoire : `@GeneratedValue` (stratégie par défaut) fait calculer l'id **par
> Hibernate** via la séquence `book_seq`, la colonne n'a pas de valeur par défaut en base. On prend
> 1000 pour ne pas croiser les ids qu'Hibernate générera. (Avec `GenerationType.IDENTITY`, c'est la
> base qui générerait l'id : bon sujet de discussion avec les stagiaires.)

Puis :

```powershell
docker compose down
```

```powershell
docker compose up -d
```

`http://localhost/api/book` doit toujours afficher **4 livres** (dont l'id 1000). S'il n'en reste
que 3 : `application.yml` est encore en `create` (fichier pas enregistré ? → `git status`).

**Pourquoi `/api` arrive au bon endroit ?** Traefik donne par défaut la priorité à la règle la plus
**longue**. `Host(...) && PathPrefix(/api)` est plus longue que `Host(...)` seule : les requêtes
`/api/...` vont à l'API, tout le reste au front.

---

## 5.5 `docker-compose.prod.yml` — pour le VPS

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
  backend: {}          # privé à cette appli (Compose le nomme demo-books_backend)
  proxy:
    external: true     # créé à l'étape 4, partagé avec Traefik

volumes:
  postgres-data:
```

Différences avec le compose local à faire remarquer :
- `image:` au lieu de `build:` — **le VPS ne compile rien**, il télécharge ;
- **aucun `ports:`**, même pas pour la DB ;
- la DB est sur `backend` seulement : Traefik et les autres applis ne peuvent pas la joindre ;
- les noms de routers sont préfixés `demo-books-` : ils doivent être **uniques sur tout le VPS** ;
- `entrypoints=websecure` (HTTPS) au lieu de `web` ;
- `restart: unless-stopped` : l'appli revient toute seule après un reboot du VPS.

On ne le lance pas en local, mais on vérifie sa syntaxe (avec le `.env` local) :

```powershell
docker compose -f docker-compose.prod.yml config --quiet
```

Aucune sortie = fichier valide.

---

## 🛠️ Dépannage

| Symptôme | Cause | Solution |
|---|---|---|
| `docker compose ps` montre l'ancienne stack (port 4200, pas de traefik) | `docker-compose.yml` pas enregistré | Ctrl+S, puis `git status` doit lister le fichier en `M` |
| Firefox : « aucun service sur le port 443 » | Firefox force le HTTPS | Taper `http://localhost` explicitement |
| Liste des livres vide, `/api/book` renvoie du HTML | Pas de Traefik local, Nginx renvoie `index.html` | Vérifier que le service `traefik` tourne |
| `INSERT` : `null value in column "id"` | L'id est généré par Hibernate, pas par la base | Donner un id explicite (`1000`) |
| Les données disparaissent au redémarrage | `ddl-auto: create` | Passer à `update` et reconstruire (`--build`) |

---

## ✅ Checklist

- [ ] `docker compose up -d --build` fonctionne en local (4 services)
- [ ] `http://localhost`, `http://localhost/api/book` et `http://localhost:8081` répondent
- [ ] Le livre ajouté en SQL survit à `docker compose down` / `up -d`
- [ ] `docker compose -f docker-compose.prod.yml config --quiet` ne dit rien
- [ ] `.env` ignoré par Git, `.env.example` commité
- [ ] `docker-compose.prod.yml` présent à la racine
- [ ] Commit + push sur `main` (la CI/CD de l'étape 6 n'existe pas encore : rien ne se déclenche)
