# 📚 demo-books

[![Build & Deploy](https://github.com/ByaSebastien/TI_Java2026_FS_Docker/actions/workflows/deploy.yml/badge.svg)](https://github.com/ByaSebastien/TI_Java2026_FS_Docker/actions/workflows/deploy.yml)
![Java](https://img.shields.io/badge/Java-17-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.4-6DB33F?logo=springboot&logoColor=white)
![Angular](https://img.shields.io/badge/Angular-19-DD0031?logo=angular&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white)
![Docker](https://img.shields.io/badge/Docker-Compose-2496ED?logo=docker&logoColor=white)
![Traefik](https://img.shields.io/badge/Traefik-v3.6-24A1C1?logo=traefikproxy&logoColor=white)

Application de démonstration **full stack et conteneurisée** : un front Angular, une API Spring Boot et
une base PostgreSQL. Elle est **déployée automatiquement** sur un VPS à chaque `push` sur `main`,
derrière un reverse proxy Traefik en HTTPS.

🌐 **En ligne :** <https://demo.byasebastien.be>

> Projet pédagogique : il montre, de bout en bout, comment on passe d'un projet sur son PC à une appli en
> production, avec les pratiques d'un vrai projet. Images Docker optimisées, secrets hors du code, CI/CD,
> HTTPS automatique, sauvegardes et rollback.

---

## Sommaire

- [Architecture](#-architecture)
- [Le trajet d'une requête](#-le-trajet-dune-requête)
- [CI/CD : du push à la prod](#-cicd--du-push-à-la-prod)
- [Stack technique](#-stack-technique)
- [Structure du projet](#-structure-du-projet)
- [Lancer le projet en local](#-lancer-le-projet-en-local)
- [Local vs production](#-local-vs-production)
- [Déploiement et guides](#-déploiement-et-guides)

---

## 🏗 Architecture

```mermaid
flowchart TB
    user(["👤 Navigateur"])

    subgraph VPS["🖥️ VPS Debian 12"]
        direction TB

        subgraph infra["/opt/infra : installé une fois"]
            traefik["🔀 Traefik<br/>reverse proxy · HTTPS Let's Encrypt"]
            portainer["🐳 Portainer<br/>gestion Docker"]
        end

        subgraph app["/opt/apps/demo-books : géré par la CI"]
            front["🅰️ front<br/>Nginx · fichiers Angular"]
            api["🍃 api<br/>Spring Boot"]
            db[("🐘 PostgreSQL<br/>volume persistant")]
        end
    end

    user -- "HTTPS :443<br/>(:80 → redirection)" --> traefik
    traefik -- "demo.#lt;domaine#gt;/" --> front
    traefik -- "demo.#lt;domaine#gt;/api/*<br/>(préfixe /api retiré)" --> api
    traefik -- "portainer.#lt;domaine#gt;" --> portainer
    api -- "réseau privé backend" --> db

    classDef proxy fill:#24A1C1,stroke:#1a7a93,color:#fff
    classDef data fill:#4169E1,stroke:#2c4aa8,color:#fff
    class traefik proxy
    class db data
```

**Les principes :**

| Principe | Concrètement |
|---|---|
| **Un seul point d'entrée** | Seul Traefik ouvre des ports (80/443). L'API, le front et la base n'en publient **aucun**. |
| **HTTPS centralisé** | Traefik obtient et renouvelle seul les certificats Let's Encrypt pour chaque sous-domaine. |
| **Base isolée** | PostgreSQL est sur un réseau Docker privé (`backend`) : seule l'API peut lui parler. |
| **Même origine** | Le front et l'API partagent le même domaine, donc pas besoin de configurer le CORS. |
| **Infra séparée des applis** | Traefik et Portainer vivent à part. Ajouter une appli ne demande que des **labels Docker**. |

### Les réseaux Docker

```mermaid
flowchart LR
    subgraph proxy["réseau proxy (partagé, externe)"]
        traefik["Traefik"]
        portainer["Portainer"]
        front["front"]
        api1["api"]
    end

    subgraph backend["réseau backend (privé à l'appli)"]
        api2["api"]
        db[("db")]
    end

    api1 -. "même conteneur,<br/>2 réseaux" .- api2
```

L'API est le **seul pont** entre les deux réseaux. Traefik ne voit pas la base, et la base ne voit pas
Internet.

---

## 🔀 Le trajet d'une requête

```mermaid
sequenceDiagram
    autonumber
    participant B as 👤 Navigateur
    participant T as Traefik
    participant F as front (Nginx)
    participant A as api (Spring)
    participant D as PostgreSQL

    B->>T: GET https://demo.#lt;domaine#gt;/
    T->>F: GET /  (router demo-books-front)
    F-->>B: index.html + JS/CSS Angular

    B->>T: GET https://demo.#lt;domaine#gt;/api/book
    Note over T: Router demo-books-api (priorité plus haute)<br/>Middleware StripPrefix : /api/book → /book
    T->>A: GET /book
    A->>D: SELECT * FROM book
    D-->>A: lignes
    A-->>B: JSON des livres
```

> 💡 Les deux routers écoutent sur le même domaine. Traefik donne la priorité à la règle la **plus longue** :
> `Host(...) && PathPrefix(/api)` passe avant `Host(...)`. Les requêtes `/api/...` vont donc à Spring, et
> tout le reste va à Angular.

---

## 🚀 CI/CD : du push à la prod

```mermaid
flowchart LR
    dev(["👩‍💻 git push<br/>sur main"]) --> gh

    subgraph gh["GitHub Actions"]
        direction TB
        subgraph build["job build (en parallèle)"]
            ba["🍃 build api"]
            bf["🅰️ build front"]
        end
        deploy["🚚 job deploy<br/>environnement production"]
        build --> deploy
    end

    ba -- "push image" --> ghcr[("📦 GHCR<br/>ghcr.io")]
    bf -- "push image" --> ghcr
    deploy -- "SSH (utilisateur deploy)" --> vps["🖥️ VPS<br/>compose pull + up -d"]
    ghcr -- "pull" --> vps
    vps --> check{"✅ curl<br/>/api/book"}
```

| Étape | Ce qui se passe |
|---|---|
| **build** (×2) | Construit les images `api` et `front` et les pousse sur GHCR, taguées avec le **SHA du commit** et `latest`. Le cache Docker accélère les builds suivants. |
| **deploy** | Génère le `.env` à partir des secrets GitHub, copie le compose sur le VPS, puis s'y connecte en SSH pour lancer `docker compose pull` et `up -d`. |
| **vérification** | Appelle `https://demo.<domaine>/api/book`. Si l'API ne répond pas, le workflow passe **au rouge**. |

**Les points de sécurité :**
- aucun secret dans le code : tout passe par l'Environment GitHub `production` ;
- un utilisateur `deploy` dédié sur le VPS, avec sa propre clé SSH ;
- l'identité du serveur est vérifiée (`known_hosts`) ;
- le login GHCR utilise le jeton éphémère du job, donc aucun mot de passe n'est stocké sur le VPS.

**Rollback :** `git revert <commit>`, puis `git push`. La CI redéploie la version précédente.

---

## 🧰 Stack technique

| Couche | Technologie | Détails |
|---|---|---|
| Front | **Angular 19** | Servi en statique par **Nginx** (gzip, cache long sur les fichiers hashés) |
| API | **Spring Boot 3.4**, Java 17 | Spring Data JPA, Lombok, image **JRE Alpine**, utilisateur non-root |
| Base | **PostgreSQL 17** | Volume persistant, healthcheck, sauvegarde quotidienne |
| Reverse proxy | **Traefik v3.6** | Routage par labels Docker, Let's Encrypt, redirection HTTP → HTTPS |
| Supervision | **Portainer CE** | Conteneurs, logs, terminal |
| CI/CD | **GitHub Actions** + **GHCR** | Build matrix, cache, déploiement SSH, vérification |
| Hébergement | **VPS Debian 12** | SSH par clé uniquement, UFW, fail2ban, mises à jour automatiques |

---

## 📁 Structure du projet

```
.
├── .github/workflows/
│   └── deploy.yml            # CI/CD : build → GHCR → déploiement sur le VPS
├── bend/                     # API Spring Boot
│   ├── Dockerfile            # multi-stage : Maven → JRE Alpine, utilisateur non-root
│   └── src/main/java/be/bstorm/bend/
│       ├── controllers/      # BookController  →  GET /book
│       ├── entities/         # Book
│       ├── repositories/     # BookRepository (Spring Data JPA)
│       └── utils/initializer # DataInitializer : jeu de données au premier démarrage
├── fend/                     # Front Angular
│   ├── Dockerfile            # multi-stage : Node 22 → Nginx
│   └── nginx/nginx.conf      # fichiers statiques + routing Angular
├── docs/deploiement/         # 📖 guide complet, étape par étape
├── docker-compose.yml        # LOCAL : build + Traefik local
├── docker-compose.prod.yml   # PROD : images GHCR, réseaux proxy/backend
└── .env.example              # modèle des variables (le vrai .env n'est jamais commité)
```

---

## 💻 Lancer le projet en local

**Prérequis :** Docker Desktop, et le port 80 libre.

```powershell
Copy-Item .env.example .env
```

```powershell
docker compose up -d --build
```

| URL | Contenu |
|---|---|
| <http://localhost> | L'application Angular |
| <http://localhost/api/book> | L'API (JSON) |
| <http://localhost:8081> | Le dashboard Traefik local |

La base est accessible depuis ton PC seulement, sur `127.0.0.1:5432`, avec les identifiants du `.env`.

```powershell
docker compose down
```

Cette commande arrête tout. Les données restent dans le volume. Pour **repartir de zéro**, il faut
supprimer le volume :

```powershell
docker compose down -v
```

> Tape les URL avec `http://` : en local, il n'y a pas de HTTPS.

---

## ⚖️ Local vs production

| | `docker-compose.yml` (local) | `docker-compose.prod.yml` (VPS) |
|---|---|---|
| Images | Construites sur place (`build:`) | Téléchargées depuis GHCR (`image:`) |
| Traefik | Inclus, en HTTP simple | Celui de l'infra, en HTTPS, rejoint via le réseau `proxy` |
| Ports publiés | 80, 8081, et la DB sur `127.0.0.1` | **Aucun** |
| Redémarrage | Manuel | `restart: unless-stopped` |
| Secrets | `.env` local | Générés par GitHub Actions depuis l'Environment `production` |

Le local reproduit **le même routage** que la prod : si ça marche sur ton PC, ça marchera sur le VPS.

---

## 📖 Déploiement et guides

Tout le déploiement est documenté pas à pas, avec le **pourquoi** de chaque commande, dans
[`docs/deploiement`](docs/deploiement/README.md) :

| # | Guide | Résultat |
|---|---|---|
| 1 | [Domaine et DNS](docs/deploiement/01-domaine-dns.md) | Le domaine et tous ses sous-domaines pointent vers le VPS |
| 2 | [Sécuriser le VPS](docs/deploiement/02-securiser-vps.md) | SSH par clé, UFW, fail2ban, mises à jour automatiques |
| 3 | [Installer Docker](docs/deploiement/03-installer-docker.md) | Docker et Compose prêts, logs limités |
| 4 | [Traefik + Portainer](docs/deploiement/04-infra-traefik-portainer.md) | Reverse proxy HTTPS et interface de gestion |
| 5 | [Adapter le projet](docs/deploiement/05-adapter-projet.md) | Images optimisées, compose local et prod |
| 6 | [GitHub Actions](docs/deploiement/06-github-actions.md) | Déploiement automatique à chaque push |
| 7 | [Vérifications et exploitation](docs/deploiement/07-deploiement-verifications.md) | Contrôles, sauvegardes, rollback, scénario de démo |
