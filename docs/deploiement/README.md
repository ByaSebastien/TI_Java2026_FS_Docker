# Déploiement en production — Plan de jeu

Guide pas à pas pour déployer **demo-books** (Angular + Spring Boot + PostgreSQL) sur un VPS Debian 12 ou 13,
derrière **Traefik** (reverse proxy + HTTPS automatique), avec **Portainer** pour la gestion Docker
et un déploiement continu via **GitHub Actions** + **GitHub Container Registry (GHCR)**.

> Ce guide ne modifie rien tout seul : chaque étape te dit quoi faire, tu l'exécutes toi-même.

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

### Organisation sur le VPS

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

### Sous-domaines

| URL | Service |
|---|---|
| `https://demo.<domaine>` | Front Angular |
| `https://demo.<domaine>/api/...` | API Spring (le `/api` est retiré par Traefik) |
| `https://portainer.<domaine>` | Portainer |
| `https://traefik.<domaine>` | Dashboard Traefik (protégé par mot de passe) |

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

L'étape 5 peut être faite **dès maintenant**, sans VPS : elle se teste entièrement en local.

### Où on en est

| Étape | État |
|---|---|
| VPS commandé (LWS, Debian 12) | ✅ |
| Domaine `byasebastien.be` acheté et actif | ✅ |
| 1. DNS (`@` et `*` vers le VPS, propagé) | ✅ |
| 2. Connexion SSH et sécurisation (PC perso + PC boulot) | ✅ |
| 3. Docker (testé : conteneurs, Internet, port 80 joignable) | ✅ |
| 4. Traefik + Portainer (HTTPS OK, Portainer initialisé) | ✅ |
| 5. Adapter le projet (testé en local avec Traefik, persistance OK) | ✅ commité et poussé |
| 6. GitHub Actions + GHCR (workflow vert, site en ligne sur `https://demo.byasebastien.be`) | ✅ |
| 7. Vérifications, sauvegardes, scénario de démo | ⏳ prochaine étape |

---

## Prérequis à rassembler

- [ ] Un nom de domaine (ex. chez LWS ou OVH)
- [ ] Un VPS Debian 12 ou 13 **sans panneau d’administration** (ni Plesk ni cPanel), **4 Go de RAM minimum**, 2 vCPU, 40 Go SSD, avec son IPv4
- [ ] Un client SSH sur ton PC (Windows 11 l'a nativement : `ssh`, `scp`, `ssh-keygen`)
- [ ] Ton repo GitHub (`ByaSebastien/TI_Java2026_FS_Docker`)
- [ ] Une adresse e-mail pour Let's Encrypt (avertissements d'expiration de certificats)

## Valeurs à noter au fur et à mesure

Garde ce tableau à jour dans un endroit **privé** (gestionnaire de mots de passe) — jamais dans le repo.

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
- Les blocs `powershell` se lancent sur **ton PC Windows** (dans PowerShell, pas cmd), les blocs `bash` **sur le VPS**.
- Dans les chemins Windows, on écrit `"$env:USERPROFILE/.ssh/..."` avec des `/` : les `\` se perdent au copier-coller.
