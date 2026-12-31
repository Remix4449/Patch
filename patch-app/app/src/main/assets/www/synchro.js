/* ---------------------------------------------------------------------------
   Synchro avec Patch pour Windows. Le téléphone échange le parc, les patchs,
   la bibliothèque, la salle et la logistique avec le PC (qui les partage
   déjà avec l'iPad). Chaque clé porte l'heure de sa dernière modification :
   la plus récente gagne. À la toute première connexion, c'est le téléphone
   qui gagne, pour qu'un PC encore vide n'efface pas le parc.
   On tire au lancement et au retour dans l'app ; on pousse 2 s après chaque
   modification. Rien ne se passe tant qu'aucune adresse n'est saisie.
--------------------------------------------------------------------------- */
const SYNC_CLES = ["patchs.v2", "patchs.hist.v1", "bibliotheque.v1", "inventaire.v1",
                   "salle.v1", "logistique.v1", "reseau.noms.v1", "eos.v1"];
const CLE_SYNC = "synchro.pc.v1";

const SYNC = (function(){
  // Sur le PC, pont-pc.js partage déjà tout : rien à faire ici.
  if(window.PATCH_PC) return { actif:false, pc:true };
  const S = Storage.prototype, poser = S.setItem;
  let meta = {};
  try { meta = JSON.parse(localStorage.getItem(CLE_SYNC)) || {}; } catch(e){}
  meta.t = meta.t || {};
  const garder = () => { try { poser.call(localStorage, CLE_SYNC, JSON.stringify(meta)); } catch(e){} };
  const etat = { actif:true, encours:false, quand:0, erreur:"" };
  let minuteur = 0;

  S.setItem = function(k, v){
    poser.call(this, k, v);
    if(this === localStorage && SYNC_CLES.includes(k)){
      meta.t[k] = Date.now();
      garder();
      clearTimeout(minuteur);
      minuteur = setTimeout(() => synchroniser(false), 2000);
    }
  };

  function base(){
    let a = String(meta.adresse || "").trim().replace(/\/+$/, "");
    if(!a) return "";
    if(!/^https?:\/\//.test(a)) a = "http://" + a;
    if(!/:\d+$/.test(a.replace(/^https?:\/\//, ""))) a += ":8080";
    return a;
  }

  async function synchroniser(tirer){
    const b = base();
    if(!b || etat.encours) return;
    etat.encours = true;
    try {
      const rep = await fetch(b + "/synchro", { cache:"no-store" });
      if(!rep.ok) throw new Error("réponse " + rep.status);
      const pc = await rep.json();
      const premiere = !meta.deja;
      const envoi = [];
      let change = false;
      SYNC_CLES.forEach(k => {
        const r = pc[k], loc = localStorage.getItem(k), lt = meta.t[k] || 0;
        if(premiere){
          if(loc != null){ meta.t[k] = lt || Date.now(); envoi.push({ k, v:loc, t:meta.t[k] }); }
          else if(r){ poser.call(localStorage, k, r.v); meta.t[k] = r.t; change = true; }
          return;
        }
        if(r && r.t > lt){
          if(tirer && r.v !== loc){ poser.call(localStorage, k, r.v); change = true; }
          if(tirer) meta.t[k] = r.t;
        } else if(loc != null && (!r || lt > r.t)) envoi.push({ k, v:loc, t:lt || Date.now() });
      });
      if(envoi.length){
        const p = await fetch(b + "/synchro", { method:"POST", body:JSON.stringify({ entrees:envoi }),
                                                headers:{ "Content-Type":"text/plain" } });
        if(!p.ok) throw new Error("réponse " + p.status);
      }
      meta.deja = true;
      garder();
      etat.quand = Date.now(); etat.erreur = "";
      if(change) location.reload();
    } catch(e){
      etat.erreur = "PC injoignable (" + (e.message || e) + ")";
    } finally { etat.encours = false; }
  }

  /* Cherche Patch pour Windows sur chaque réseau du téléphone (Wi-Fi ou
     partage de connexion), par paquets de 32 adresses. Ports 8080 à 8082 :
     le PC prend le suivant quand un autre logiciel occupe déjà le 8080. */
  async function chercher(){
    let res = [];
    try { res = JSON.parse(window.Regie && Regie.adresses ? Regie.adresses() : "[]"); } catch(e){}
    const w = typeof NET !== "undefined" && NET.wifi && NET.wifi();
    if(w && w.ip && !res.some(r => r.ip === w.ip)) res.push({ ip:w.ip, prefixe:24 });
    const bases = [...new Set(res.filter(r => !/^(127|100\.64)\./.test(r.ip)).map(r => r.ip.replace(/\.\d+$/, "")))];
    const essai = (ip, port) => {
      const ctl = new AbortController(), t = setTimeout(() => ctl.abort(), 1500);
      return fetch("http://" + ip + ":" + port + "/synchro?qui", { signal:ctl.signal, cache:"no-store" })
        .then(r => r.json()).then(o => o && o.patch === "pc" ? ip + ":" + port : null)
        .catch(() => null).finally(() => clearTimeout(t));
    };
    for(const b of bases){
      const ips = []; for(let i = 1; i < 255; i++) ips.push(b + "." + i);
      const moi = res.map(r => r.ip);
      for(let i = 0; i < ips.length; i += 32){
        const trouve = (await Promise.all(ips.slice(i, i + 32).filter(ip => !moi.includes(ip))
          .flatMap(ip => [8080, 8081, 8082].map(p => essai(ip, p))))).find(Boolean);
        if(trouve) return trouve;
      }
    }
    return "";
  }

  /* Au lancement : l'adresse connue, sinon (ou si elle ne répond plus,
     le partage de connexion change d'adresse) on cherche le PC. */
  async function demarrer(){
    if(!meta.adresse && !meta.auto) return;
    await synchroniser(true);
    if(etat.erreur && meta.auto){
      const a = await chercher();
      if(a && a !== meta.adresse){ meta.adresse = a; garder(); etat.erreur = ""; synchroniser(true); }
    }
  }
  setTimeout(demarrer, 1500);
  document.addEventListener("visibilitychange", () => { if(!document.hidden) synchroniser(true); });

  return {
    actif:true, etat,
    adresse(){ return meta.adresse || ""; },
    regler(a){ meta.adresse = String(a || "").trim(); meta.auto = false; meta.deja = false; garder(); synchroniser(true); },
    async chercher(){
      etat.encours = true; etat.erreur = "";
      const a = await chercher();
      etat.encours = false;
      if(!a){ etat.erreur = "PC introuvable : Patch est-il lancé sur le PC, sur le même réseau ?"; return ""; }
      meta.adresse = a; meta.auto = true; garder();
      await synchroniser(true);
      return a;
    },
    maintenant(){ return synchroniser(true); }
  };
})();

/* Carte « PC Patch » sous Ma salle. */
function cartePC(){
  const c = el("div", "card salle");
  if(SYNC.pc){
    c.innerHTML = `<h4>PC Patch</h4><p class="muted">Vous êtes sur le PC : le téléphone s'y relie
      avec l'adresse affichée dans la fenêtre noire de Patch.</p>`;
    return c;
  }
  c.innerHTML = `<h4>PC Patch</h4>
    <p class="muted">Partage le parc, les patchs et la logistique avec Patch pour Windows
      (et l'iPad qui le pilote), sans internet : même Wi-Fi, ou PC branché sur le partage de
      connexion du téléphone. « Chercher le PC » le retrouve même si son adresse change.</p>
    <div class="f"><label for="pc-adr">Adresse du PC</label>
      <input id="pc-adr" value="${esc(SYNC.adresse())}" placeholder="192.168.1.20:8080" inputmode="url"
        autocomplete="off" autocapitalize="off"></div>`;
  const msg = el("p", "muted");
  const ligne = () => {
    const e = SYNC.etat;
    msg.textContent = !SYNC.adresse() ? "Non relié." : e.encours ? "Synchro en cours…"
      : e.erreur ? e.erreur + "." : e.quand ? "Synchronisé à " + new Date(e.quand)
        .toLocaleTimeString("fr-FR", { hour:"2-digit", minute:"2-digit" }) + "." : "En attente.";
  };
  const suivre = (n) => { ligne(); if(SYNC.etat.encours && n < 40) setTimeout(() => suivre(n + 1), 400); };
  $("#pc-adr", c).addEventListener("change", e => { SYNC.regler(e.target.value); setTimeout(() => suivre(0), 200); });
  const b = el("button", null, "Synchroniser maintenant");
  b.onclick = () => { toucher(); SYNC.maintenant(); setTimeout(() => suivre(0), 200); };
  const ch = el("button", null, "Chercher le PC");
  ch.onclick = async () => {
    toucher(); msg.textContent = "Recherche du PC…";
    const a = await SYNC.chercher();
    if(a) $("#pc-adr", c).value = a;
    ligne();
  };
  const r = el("div", "tri"); r.append(ch, b);
  c.append(r, msg);
  ligne();
  return c;
}
