# Étape 1 — Domaine et DNS

**Objectif** : que `<domaine>` et **tous ses sous-domaines** pointent vers l'IP du VPS.

**Pourquoi** : quand un visiteur tape `https://demo.<domaine>`, son navigateur doit d'abord traduire ce
nom en adresse IP. C'est le rôle du **DNS** (Domain Name System), l'annuaire d'Internet. Tant que le DNS
ne renvoie pas l'IP du VPS, ni les visiteurs ni Let's Encrypt (qui délivre les certificats HTTPS à
l'[étape 4](04-infra-traefik-portainer.md)) ne peuvent atteindre le serveur. C'est pour cela qu'on
commence par là : la propagation peut prendre un peu de temps, et elle se fait pendant que tu avances
sur les étapes suivantes.

```
 Navigateur ──« demo.<domaine> ? »──► Résolveur DNS (FAI, 1.1.1.1…)
                                          │ demande au serveur qui fait autorité
                                          ▼
                                   Serveurs DNS du registrar (NS)
                                          │ « A = <ip-vps> »
 Navigateur ◄──────── <ip-vps> ───────────┘
     │
     └──── HTTPS ────► VPS (Traefik)
```

## 1.1 Choisir où gérer le domaine

**Objectif** : avoir un domaine et un endroit pour gérer sa **zone DNS** (la liste de ses enregistrements).

N'importe quel registrar convient (LWS, OVH…). Le plus simple est de gérer la zone DNS chez le registrar
où le domaine a été acheté : c'est lui qui, par défaut, héberge les serveurs DNS du domaine.

Le VPS peut être chez un autre hébergeur : le DNS ne fait qu'associer un nom à une IP, peu importe
où se trouve la machine derrière cette IP.

## 1.2 Créer les enregistrements DNS

**Objectif** : faire pointer le domaine nu et tous ses sous-domaines vers le VPS.

Dans l'espace client du registrar → ton domaine → **Zone DNS** (ou « Gestion DNS ») → **Ajouter une
entrée**. Les menus diffèrent entre LWS et OVH, mais les enregistrements sont les mêmes.

| Type | Sous-domaine | Cible | TTL |
|---|---|---|---|
| `A` | *(vide)* | `<ip-vps>` | 3600 |
| `A` | `*` | `<ip-vps>` | 3600 |

### Ce que signifie chaque champ

| Élément | Rôle |
|---|---|
| `A` | Associe un nom à une adresse **IPv4**. (`AAAA` est l'équivalent pour l'IPv6.) |
| Sous-domaine *(vide)* ou `@` | Le domaine lui-même : `<domaine>`. |
| Sous-domaine `*` | Le **wildcard** : n'importe quel sous-domaine (`demo.`, `portainer.`, `traefik.`, futures applis…). |
| Cible | L'adresse vers laquelle le nom pointe : l'IPv4 du VPS. |
| TTL | *Time To Live*, en secondes : combien de temps les résolveurs DNS gardent la réponse en cache avant de redemander. |

**Pourquoi le wildcard `*`** : sans lui, il faudrait créer un enregistrement par sous-domaine, et
revenir chez le registrar à chaque nouvelle appli. Avec `*`, tous les sous-domaines arrivent sur le
VPS, et c'est **Traefik** qui décide ensuite quel conteneur répond, d'après le nom demandé. Le DNS
amène le visiteur à la bonne machine, Traefik l'amène au bon service.

> 💡 **À retenir** : un enregistrement explicite (ex. `mail`, `www`) est **prioritaire** sur le
> wildcard `*`. Le wildcard ne s'applique qu'aux noms qui ne sont déclarés nulle part ailleurs.

### Faire le tri dans la zone par défaut (exemple LWS)

Une zone neuve contient déjà des enregistrements créés par le registrar, qui pointent vers son
hébergement mutualisé. On adapte cette zone pour qu'elle serve le VPS, tout en conservant ce qui
concerne l'e-mail.

| Type | Enregistrement | Valeur par défaut | Action | Pourquoi |
|---|---|---|---|---|
| `A` | `@` | IP de l'hébergement LWS | ✏️ Modifier → `<ip-vps>` | Le domaine doit pointer vers le VPS |
| `AAAA` | `@` | IPv6 de l'hébergement LWS | 🗑️ Supprimer | Voir ci-dessous |
| *(nouveau)* `A` | `*` | — | ➕ Ajouter → `<ip-vps>` | Wildcard : tous les sous-domaines |
| `CNAME` | `ftp` | `@` | 🗑️ Supprimer | Pas de FTP sur ce serveur |
| `CNAME` | `www` | `@` | ✅ Garder | Un `CNAME` est un alias : `www` suit automatiquement `@`, donc le VPS |
| `A` | `mail` | IP mail LWS | ✅ Garder | E-mail `@<domaine>` fourni par LWS |
| `CNAME` | `imap`, `pop`, `smtp` | `mail.<domaine>.` | ✅ Garder | Idem |
| `MX`, `TXT` (SPF, DKIM) | | | ✅ Garder | Réception et authentification des mails |
| `NS` | `@` | `nsXX.lwsdns.com.` | ✅ **Ne jamais toucher** | Désignent les serveurs DNS qui font autorité pour le domaine |

**Pourquoi supprimer l'`AAAA`** : un client qui dispose de l'IPv6 (beaucoup de connexions fixes et
mobiles, et Let's Encrypt, qui teste l'IPv6 en priorité) utilise l'enregistrement `AAAA` s'il existe.
Dans ce guide, le VPS n'est joint qu'en **IPv4** : l'`AAAA` par défaut enverrait donc ces clients vers
l'hébergement LWS, et non vers le VPS. En le supprimant, tout le monde passe par l'IPv4, donc par le VPS.

> 🎓 **Pour les stagiaires** : la règle générale est de n'ajouter un `AAAA` que si l'IPv6 est
> réellement configurée et ouverte sur le serveur. Un nom doit toujours mener au même serveur, quelle
> que soit la version d'IP utilisée.

**Pourquoi ne jamais toucher aux `NS`** : ces lignes indiquent au reste d'Internet **quels serveurs**
détiennent la zone. Les modifier reviendrait à dire « ma zone est ailleurs » : plus aucun de tes
enregistrements ne serait consulté.

### TTL et propagation

Le TTL règle la durée de mise en cache. Quand tu modifies un enregistrement, les résolveurs qui ont
déjà en cache l'ancienne valeur la gardent jusqu'à expiration de **l'ancien** TTL. Par exemple, si
l'ancien `A @` avait un TTL de 6 h, certains résolveurs peuvent renvoyer l'ancienne IP jusqu'à 6 h.
C'est ce qu'on appelle la « propagation ».

Pour les nouvelles lignes, un TTL long (1 h, voire 6 h) convient très bien : l'IP du VPS ne changera
pas souvent, et un cache long allège les requêtes DNS.

## 1.3 Vérifier

**Objectif** : confirmer que les enregistrements sont corrects, puis qu'ils sont visibles depuis Internet.

**Pourquoi en deux temps** : on interroge d'abord le **serveur DNS qui fait autorité** (celui du
registrar). Il reflète la zone immédiatement, sans cache : c'est la preuve que la configuration est
juste. On interroge ensuite un **résolveur public** pour voir ce que voient réellement les visiteurs.

### Sur le serveur DNS du registrar

Le nom du serveur se trouve dans les lignes `NS` de la zone (ex. `ns17.lwsdns.com` chez LWS).
Dans PowerShell sur ton PC :

```powershell
Resolve-DnsName <domaine> -Type A -Server ns17.lwsdns.com
```

```powershell
Resolve-DnsName portainer.<domaine> -Type A -Server ns17.lwsdns.com
```

| Élément | Rôle |
|---|---|
| `Resolve-DnsName` | Commande PowerShell qui interroge le DNS (équivalent de `nslookup` / `dig`) |
| `-Type A` | Demande uniquement l'enregistrement IPv4 |
| `-Server ns17.lwsdns.com` | Interroge directement ce serveur, au lieu du résolveur configuré sur ton PC (et de son cache) |

**Résultat attendu** : les deux commandes répondent `<ip-vps>`. La seconde prouve que le wildcard `*`
fonctionne, car `portainer` n'est déclaré nulle part.

### Sur un résolveur public

On utilise celui de Cloudflare (`1.1.1.1`), comme le ferait un visiteur quelconque :

```powershell
Resolve-DnsName demo.<domaine> -Type A -Server 1.1.1.1
```

**Résultat attendu** : `<ip-vps>`. Le DNS est propagé. Si c'est encore l'ancienne IP qui s'affiche,
le résolveur sert sa copie en cache : elle sera renouvelée au plus tard à l'expiration de l'ancien TTL.

### Absence d'IPv6

```powershell
Resolve-DnsName <domaine> -Type AAAA -Server ns17.lwsdns.com
```

**Résultat attendu** : aucune adresse, seulement une ligne `SOA` dans la section `Authority`.
Le `SOA` (*Start Of Authority*) est la fiche d'identité de la zone : le serveur le renvoie pour dire
« je fais bien autorité pour ce domaine, et il n'existe pas d'enregistrement de ce type ».

## ✅ Checklist

- [ ] `A @` et `A *` vers l'IP du VPS
- [ ] `AAAA` par défaut supprimé
- [ ] Enregistrements mail et `NS` intacts
- [ ] Un sous-domaine quelconque répond avec l'IP du VPS, sur le DNS du registrar **et** sur `1.1.1.1`
