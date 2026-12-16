# Étape 7 — Premier déploiement, vérifications et démo

## 7.1 Premier déploiement

Le push de l'étape 6 l'a déclenché. Dans **Actions**, tu dois voir :

1. `Build api` et `Build front` en parallèle (le premier build est lent, environ 3 à 6 min ;
   les suivants profitent du cache) ;
2. `Deploy production` (en attente de ta validation si tu as activé *Required reviewers*) ;
3. tout en vert, avec le lien `https://demo.<domaine>` affiché sur le résumé du run.

## 7.2 Vérifications

| Test | Attendu |
|---|---|
| `https://demo.<domaine>` | L'appli Angular avec la liste des livres, cadenas valide |
| `https://demo.<domaine>/api/book` | Le JSON des livres |
| `http://demo.<domaine>` | Redirigé vers HTTPS |
| `https://traefik.<domaine>` | Les routers `demo-books-api` et `demo-books-front` apparaissent |
| `https://portainer.<domaine>` | Stack `demo-books` avec 3 conteneurs *running* |
| Depuis ton PC : `Test-NetConnection <ip-vps> -Port 5432` | **Échec** : la DB n'est pas exposée ✅ |

Sur le VPS :

```bash
cd /opt/apps/demo-books
docker compose ps
docker compose logs -f api
cat .env | grep IMAGE_TAG      # le SHA du commit déployé
```

## 7.3 Rollback (revenir à une version précédente)

Toutes les images restent sur GHCR, taguées par SHA. Deux façons de revenir en arrière :

**Propre (recommandé)** : `git revert <commit>` puis push → la CI redéploie l'ancienne version.

**D'urgence, sur le VPS** :

```bash
cd /opt/apps/demo-books
sed -i 's/^IMAGE_TAG=.*/IMAGE_TAG=<ancien-sha>/' .env
docker compose pull && docker compose up -d
```

> Le pull d'images privées demande un login GHCR. Pour ce cas d'urgence, crée un token GitHub
> *classic* avec seulement `read:packages`, et fais `docker login ghcr.io` avec ce token. Ensuite,
> fais `docker logout ghcr.io`.

## 7.4 Sauvegarde de la base (à ne pas oublier !)

Le volume Docker n'est **pas** une sauvegarde. Dump quotidien avec 7 jours de rétention :

```bash
sudo mkdir -p /opt/backups/demo-books
sudo chown deploy:deploy /opt/backups/demo-books
sudo nano /etc/cron.d/demo-books-backup
```

```
# Tous les jours à 3h : dump compressé, on garde 7 jours
0 3 * * * deploy cd /opt/apps/demo-books && docker compose exec -T db sh -c 'pg_dump -U "$POSTGRES_USER" "$POSTGRES_DB"' | gzip > /opt/backups/demo-books/$(date +\%F).sql.gz && find /opt/backups/demo-books -name '*.sql.gz' -mtime +7 -delete
```

Restauration :

```bash
cd /opt/apps/demo-books
gunzip -c /opt/backups/demo-books/<date>.sql.gz | docker compose exec -T db sh -c 'psql -U "$POSTGRES_USER" "$POSTGRES_DB"'
```

> Une sauvegarde sur le même serveur ne protège pas d'une perte du VPS : copie régulièrement le dossier
> ailleurs (snapshot de l'hébergeur, `scp` vers ton PC, stockage objet…).

## 7.5 Ajouter une nouvelle appli plus tard

1. Dans le repo de la nouvelle appli : un `docker-compose.prod.yml` qui rejoint le réseau `proxy`,
   avec des labels Traefik et des **noms de routers uniques** (préfixe = nom de l'appli).
2. Sur le VPS : `/opt/apps/<nouvelle-app>` appartenant à `deploy`.
3. Le même workflow, en changeant `APP_DIR` et `APP_DOMAIN` (ex. `autre.<domaine>`).

Il n'y a rien à toucher dans le DNS (grâce au wildcard) ni dans Traefik.

## 7.6 Scénario de démo pour les stagiaires

1. **Architecture** : schéma du [README](README.md) : qui parle à qui, et pourquoi seul Traefik est exposé.
2. **Local d'abord** : `docker compose up -d --build`, puis le dashboard Traefik sur `localhost:8081`,
   et `localhost/api/book`.
3. **Le live** : modifier un texte visible dans Angular → commit → push.
4. **Suivre la CI** dans l'onglet Actions : matrix, cache, jobs liés, environnement, (validation manuelle).
5. **Portainer** : voir le conteneur `front` redémarrer avec la nouvelle image, ses logs, son terminal.
6. **Dashboard Traefik** : les routers, le middleware `stripprefix`, les certificats.
7. **Rafraîchir le site** : la modif est en ligne, en HTTPS, sans aucune commande lancée à la main.
8. **Bonus sécurité** : `Test-NetConnection <ip-vps> -Port 5432` échoue, et on explique pourquoi.
9. **Bonus incident** : pousser une API qui plante → le test `curl` rend la CI rouge → `git revert`.

## 7.7 Maintenance courante

| Quand | Quoi |
|---|---|
| Automatique | Mises à jour de sécurité Debian (unattended-upgrades) |
| Chaque mois | `sudo apt update && sudo apt full-upgrade`, redémarrer si un nouveau noyau est installé |
| Chaque mois | `cd /opt/infra && docker compose pull && docker compose up -d` (Traefik/Portainer) |
| Chaque mois | `docker system df`, puis `docker image prune -a` si le disque se remplit |
| De temps en temps | Vérifier qu'une sauvegarde se restaure vraiment |
