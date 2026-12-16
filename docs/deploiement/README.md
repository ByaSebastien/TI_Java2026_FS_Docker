# Déploiement en production — Plan de jeu

Ce guide explique pas à pas comment déployer **demo-books** (Angular + Spring Boot + PostgreSQL) sur
un VPS Debian 12 ou 13. L'appli tourne derrière **Traefik** (reverse proxy + HTTPS automatique), avec
**Portainer** pour gérer Docker, et elle se déploie en continu grâce à **GitHub Actions** et au
**GitHub Container Registry (GHCR)**.

> Ce guide ne modifie rien tout seul : chaque étape te dit quoi faire et pourquoi, et tu l'exécutes
> toi-même. C'est en tapant les commandes qu'on comprend ce qu'elles font.

---

## Architecture cible

```
                         Internet
                             │  ports 80 / 443 uniquement
                     ┌───────▼────────┐
                     │    Traefik     │  HTTPS Let's Encrypt, redirection HTTP→HTTPS
                     └──┬─────┬─────┬─┘
        réseau "proxy"  │     │     │   (réseau Docker partagé entre toutes les applis)
     ┌──────────────────┘     │     └───────────────────┐
     │                        │                         │
 demo.<domaine>/        demo.<domaine>/api/*     portainer.<domaine>
 ┌───────────┐          ┌─────────────┐          ┌───────────┐
 │  front    │          │    api      │          │ Portainer │
 │  (Nginx,  │          │ (Spring)    │          └───────────┘
 │  statique)│          └──────┬──────┘
 └───────────┘                 │ réseau "backend" (privé à l'appli)
                         ┌─────▼──────┐
                         │ PostgreSQL │  jamais exposé
                         └────────────┘


 GitHub (push sur main)
   └─► GitHub Actions : build des images ─► push sur ghcr.io
                       └─► SSH sur le VPS ─► docker compose pull && up -d
```

### Le rôle de chaque brique

| Brique | Rôle | Pourquoi on l'utilise |
|---|---|---|
| **Traefik** | Reverse proxy : reçoit toutes les requêtes HTTP/HTTPS et les envoie au bon conteneur selon le nom de domaine et le chemin | Il lit la configuration directement dans les **labels Docker** des conteneurs : ajouter une appli ne demande aucune modification de Traefik. Il obtient et renouvelle seul les certificats **Let's Encrypt**. |
| **Portainer** | Interface web pour voir et gérer les conteneurs, images, volumes et logs | Pratique pour observer l'état du serveur et pour une démo, sans remplacer la ligne de commande. |
| **GHCR** (`ghcr.io`) | Registre d'images Docker hébergé par GitHub | Les images sont construites **une fois** sur GitHub, puis simplement téléchargées par le VPS. Le serveur ne compile rien : il reste léger et chaque version est identifiée par un tag (le SHA du commit). |
| **GitHub Actions** | Automatisation déclenchée à chaque `push` sur `main` | Build, publication des images et déploiement sur le VPS sans intervention manuelle : ce qui est sur `main` est ce qui tourne en prod. |
| **PostgreSQL** | Base de données de l'appli | Elle vit sur un réseau Docker privé (`backend`) : seule l'API peut lui parler, elle n'a aucun port ouvert sur Internet. |

### Pourquoi un seul point d'entrée

Seul Traefik écoute sur les ports **80** et **443** du VPS. Les conteneurs des applis n'exposent
**aucun port** sur la machine : ils sont joignables uniquement à travers Traefik, via le réseau Docker
partagé `proxy`.

Ce choix apporte trois choses :
- **Sécurité** : une seule porte ouverte, donc une seule porte à surveiller. La base de données et les
  services internes restent invisibles depuis Internet.
- **HTTPS partout, une seule fois** : Traefik gère les certificats pour tous les sous-domaines. Les
  applis, elles, parlent en HTTP simple à l'intérieur du serveur.
- **Plusieurs applis sur un seul VPS** : un port ne peut être utilisé que par un seul programme.
  Traefik partage les ports 80/443 entre toutes les applis en aiguillant selon le nom de domaine
  (`demo.`, `portainer.`…).

### Pourquoi séparer l'infra et les applis

```
/opt/infra/                  ← installé UNE fois, à la main (Traefik + Portainer)
  docker-compose.yml
  .env
  traefik/traefik.yml
  traefik/letsencrypt/acme.json   (créé automatiquement)

/opt/apps/demo-books/        ← géré par GitHub Actions à chaque déploiement
  docker-compose.yml
  .env

/opt/apps/<autre-app>/       ← plus tard : même principe, juste des labels Traefik
```

- **L'infra** (`/opt/infra`) est commune à tout le serveur. Elle change rarement et on la gère à la
  main, en tant qu'administrateur.
- **Chaque appli** (`/opt/apps/<nom>`) a son propre `docker-compose.yml` et son propre `.env`. Elle est
  déployée automatiquement par l'utilisateur `deploy`, qui n'a pas besoin de toucher à l'infra.

Résultat : redéployer ou supprimer une appli n'a aucun effet sur Traefik, Portainer ni les autres
applis. Et ajouter une nouvelle appli revient à créer un dossier dans `/opt/apps` avec les bons labels
Traefik.

> 💡 **À retenir** : l'infra est le socle stable, les applis sont des locataires qui s'y branchent via
> le réseau `proxy` et des labels. Le socle ne connaît pas ses locataires à l'avance.

### Sous-domaines

| URL | Service |
|---|---|
| `https://demo.<domaine>` | Front Angular |
| `https://demo.<domaine>/api/...` | API Spring (le `/api` est retiré par Traefik) |
| `https://portainer.<domaine>` | Portainer |
| `https://traefik.<domaine>` | Dashboard Traefik (protégé par mot de passe) |

Le front et l'API partagent le **même domaine** : le navigateur considère qu'ils ont la même origine,
donc aucune configuration CORS n'est nécessaire. Traefik distingue les deux grâce au préfixe `/api`.

---

## Les étapes

| # | Étape | Où | Durée estimée |
|---|---|---|---|
| 1 | [Domaine et DNS](01-domaine-dns.md) | Registrar (LWS, OVH…) | 15 min (+ propagation) |
| 2 | [Se connecter et sécuriser le VPS](02-securiser-vps.md) | PC + VPS | 45-60 min |
| 3 | [Installer Docker](03-installer-docker.md) | VPS | 15 min |
| 4 | [Infra : Traefik + Portainer](04-infra-traefik-portainer.md) | VPS | 30-45 min |
| 5 | [Adapter le projet pour la prod](05-adapter-projet.md) | Ton PC / repo | 45 min |
| 6 | [CI/CD GitHub Actions + GHCR](06-github-actions.md) | GitHub + VPS | 45 min |
| 7 | [Premier déploiement, vérifications et démo](07-deploiement-verifications.md) | Partout | 30 min |

L'étape 5 peut être faite **dès le départ**, sans VPS : elle se teste entièrement en local.

### Parcours : ce que tu obtiens à chaque étape

| Étape | À la fin, tu as… |
|---|---|
| 1. [Domaine et DNS](01-domaine-dns.md) | Le domaine et **tous** ses sous-domaines qui pointent vers l'IP du VPS. |
| 2. [Sécuriser le VPS](02-securiser-vps.md) | Une connexion SSH par clé avec le raccourci `ssh vps`, un utilisateur admin, root et les mots de passe désactivés en SSH, un pare-feu (UFW), Fail2ban et les mises à jour de sécurité automatiques. |
| 3. [Installer Docker](03-installer-docker.md) | Docker et Compose installés et testés : un conteneur démarre, accède à Internet et répond depuis ton navigateur. Les logs sont limités en taille. |
| 4. [Traefik + Portainer](04-infra-traefik-portainer.md) | L'infra en place : `https://portainer.<domaine>` et le dashboard Traefik accessibles en HTTPS avec un certificat valide. |
| 5. [Adapter le projet](05-adapter-projet.md) | Des images de prod optimisées, un `docker-compose.prod.yml` avec les labels Traefik, testés en local. |
| 6. [GitHub Actions + GHCR](06-github-actions.md) | Un `push` sur `main` construit les images, les publie sur GHCR et met à jour le VPS automatiquement. |
| 7. [Vérifications et démo](07-deploiement-verifications.md) | L'appli en ligne sur `https://demo.<domaine>`, vérifiée de bout en bout, une sauvegarde nocturne de la base dont la restauration est testée, une procédure de rollback et un déroulé de démo. |

---

## Prérequis à rassembler

- [ ] Un nom de domaine (ex. chez LWS ou OVH)
- [ ] Un VPS Debian 12 ou 13 **sans panneau d'administration** (ni Plesk ni cPanel), **4 Go de RAM minimum**, 2 vCPU, 40 Go SSD, avec son IPv4
- [ ] Un client SSH sur ton PC (Windows 11 l'a nativement : `ssh`, `scp`, `ssh-keygen`)
- [ ] Ton repo GitHub (`ByaSebastien/TI_Java2026_FS_Docker`)
- [ ] Une adresse e-mail pour Let's Encrypt (avertissements d'expiration de certificats)

Pourquoi ces choix :
- **Sans panneau d'administration** : Plesk ou cPanel occupent déjà les ports 80/443 et gèrent
  eux-mêmes le serveur web. Ici, c'est Traefik qui doit avoir la main sur ces ports.
- **4 Go de RAM** : la JVM de Spring Boot, PostgreSQL, Traefik et Portainer tournent en même temps.
  Avec moins, le serveur manque de marge.

## Valeurs à noter au fur et à mesure

Garde ce tableau à jour dans un endroit **privé** (gestionnaire de mots de passe), jamais dans le
repo : un repo est fait pour être partagé, un secret ne doit pas l'être.

| Clé | Valeur |
|---|---|
| IP du VPS | |
| Nom de domaine | |
| Utilisateur admin SSH | |
| Utilisateur de déploiement | `deploy` |
| Mot de passe dashboard Traefik | |
| Mot de passe admin Portainer | |
| Mot de passe PostgreSQL prod | |

## Conventions de ce guide

- `<domaine>` → ton nom de domaine, ex. `mondomaine.be`
- `<ip-vps>` → l'IPv4 du VPS
- `<admin>` → ton utilisateur personnel sur le VPS (ex. `seb`)
- `ssh vps` → le raccourci de connexion créé à l'[étape 2](02-securiser-vps.md)
- Les blocs `powershell` se lancent **dans PowerShell sur ton PC Windows** (pas dans cmd). Les blocs
  `bash` se lancent **connecté au VPS** (`ssh vps`).
- Dans les chemins Windows, on écrit `"$env:USERPROFILE/.ssh/..."`, entre guillemets et avec des `/`.
  PowerShell accepte les deux sortes de barres, et cette écriture se copie-colle sans risque d'altérer
  le chemin.
