# Page web privée (parc et prêts)

Le téléphone envoie le parc et les prêts à un Worker Cloudflare, servi sur un
sous-domaine protégé par Cloudflare Access. Rien ne part d'un téléphone tant
que l'adresse et le jeton de service ne sont pas saisis dans Parc > Ma salle >
« Page web privée ». Aucune donnée ni aucun secret dans ce dépôt.

Mise en place (une fois) :

1. Cloudflare Zero Trust > Access > Applications : application « Self-hosted »
   sur le sous-domaine (ex. `parc.mondomaine.fr`), politique *Allow* limitée à
   son e-mail, plus une politique *Service Auth* qui accepte un jeton de
   service (Access > Service credentials > Service Tokens).
2. Jeton d'API Cloudflare (modèle « Edit Cloudflare Workers » + Zone DNS Edit)
   et identifiant du compte, mis dans GitHub en secrets `CLOUDFLARE_API_TOKEN`
   et `CLOUDFLARE_ACCOUNT_ID` ; variable `PAGE_DOMAINE` = le sous-domaine.
3. Actions > « Page web privée » > Run workflow.
4. Dans l'app : adresse, Client ID et Client Secret du jeton de service.
