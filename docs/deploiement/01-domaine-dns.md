# Étape 1 — Domaine et DNS

**Objectif** : que `<domaine>` et **tous ses sous-domaines** pointent vers l'IP du VPS.

## 1.1 Acheter le domaine

N’importe quel registrar convient (LWS, OVH…). Le plus pratique : gérer la zone DNS chez le registrar où le domaine a été acheté.
Le VPS peut être chez un autre hébergeur, ça ne change rien.

## 1.2 Créer les enregistrements DNS

Dans l'espace client du registrar → ton domaine → **Zone DNS** (ou « Gestion DNS ») → **Ajouter une entrée**. Les menus diffèrent entre LWS et OVH, mais les enregistrements sont les mêmes.

| Type | Sous-domaine | Cible | TTL |
|---|---|---|---|
| `A` | *(vide)* | `<ip-vps>` | 3600 |
| `A` | `*` | `<ip-vps>` | 3600 |
| `AAAA` | *(vide)* | `<ipv6-vps>` | 3600 *(seulement si le VPS a une IPv6)* |
| `AAAA` | `*` | `<ipv6-vps>` | 3600 *(idem)* |

L'enregistrement **wildcard `*`** fait pointer *n'importe quel* sous-domaine (`demo.`, `portainer.`,
`traefik.`, futures applis…) vers le VPS. Tu n'auras plus jamais à toucher au DNS pour ajouter une appli.

> ⚠️ Les registrars créent souvent des enregistrements par défaut (A vers un serveur de parking, `www` en CNAME…).
> Supprime ou modifie ceux qui entrent en conflit avec les tiens.

> ⚠️ N'ajoute un `AAAA` que si l'IPv6 est **réellement configurée** sur le VPS. Un AAAA qui pointe
> dans le vide fait échouer Let's Encrypt (il teste en IPv6 en priorité).

### Cas réel : zone par défaut chez LWS

Une zone LWS neuve contient déjà des enregistrements qui pointent vers l'hébergement mutualisé LWS.
Voici ce qu'on en a fait :

| Type | Enregistrement | Valeur par défaut | Action | Pourquoi |
|---|---|---|---|---|
| `A` | `@` | IP de l'hébergement LWS | ✏️ Modifier → `<ip-vps>` | Le domaine doit pointer vers le VPS |
| `AAAA` | `@` | IPv6 de l'hébergement LWS | 🗑️ Supprimer | Enverrait les visiteurs IPv6 (et Let's Encrypt) chez LWS, pas sur le VPS |
| *(nouveau)* `A` | `*` | — | ➕ Ajouter → `<ip-vps>` | Wildcard : tous les sous-domaines |
| `CNAME` | `ftp` | `@` | 🗑️ Supprimer | Pas de FTP |
| `CNAME` | `www` | `@` | ✅ Garder | Suit automatiquement `@` |
| `A` | `mail` | IP mail LWS | ✅ Garder | E-mail `@<domaine>` fourni par LWS |
| `CNAME` | `imap`, `pop`, `smtp` | `mail.<domaine>.` | ✅ Garder | Idem |
| `MX`, `TXT` (SPF, DKIM) | | | ✅ Garder | Idem (réception et authentification des mails) |
| `NS` | `@` | `nsXX.lwsdns.com.` | ✅ **Ne jamais toucher** | Désignent les serveurs DNS du domaine |

> Un enregistrement explicite (ex. `mail`, `www`) est prioritaire sur le wildcard `*` :
> les lignes mail continuent donc de fonctionner normalement.

> ⏱️ Si l'ancien `A @` avait un TTL de 6 h, certains serveurs DNS peuvent garder l'ancienne IP
> jusqu'à 6 h. Le TTL des nouvelles lignes peut rester à 6 h : l'IP du VPS ne changera pas souvent.

## 1.3 Vérifier

**Directement sur les serveurs DNS du registrar** (à jour immédiatement, pas d'attente de propagation).
Le nom du serveur est dans les lignes `NS` de la zone (ex. `ns17.lwsdns.com` chez LWS) :

```powershell
Resolve-DnsName <domaine> -Type A -Server ns17.lwsdns.com
```

```powershell
Resolve-DnsName portainer.<domaine> -Type A -Server ns17.lwsdns.com
```

Les deux doivent répondre `<ip-vps>`. Le second prouve que le wildcard `*` fonctionne
(`portainer` n'est déclaré nulle part).

**Sur un DNS public** (Cloudflare), pour vérifier la propagation :

```powershell
Resolve-DnsName demo.<domaine> -Type A -Server 1.1.1.1
```

- `<ip-vps>` → propagé ✅
- l'ancienne IP → encore en cache, patienter (au maximum la durée de l'ancien TTL).

**L'IPv6 a bien disparu** :

```powershell
Resolve-DnsName <domaine> -Type AAAA -Server ns17.lwsdns.com
```

Aucune adresse ne doit s'afficher : seulement une ligne `SOA` (section `Authority`), qui signifie
« pas d'enregistrement de ce type ».

## ✅ Checklist

- [ ] `A @` et `A *` vers l'IP du VPS
- [ ] Ancien `AAAA` supprimé
- [ ] Enregistrements mail et `NS` intacts
- [ ] Un sous-domaine quelconque répond avec l'IP du VPS, sur le DNS du registrar **et** sur `1.1.1.1`
