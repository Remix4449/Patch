/* ---------------------------------------------------------------------------
   Pont entre l'interface et la couche réseau native (classe Java Regie).
   Dans un navigateur, window.Regie n'existe pas : on rejoue les jeux de
   démonstration de common.js, avec la même forme de données et le même tempo.
   Toutes les méthodes suivent le même contrat : démarrer, interroger, arrêter.
--------------------------------------------------------------------------- */

const PONT = typeof window !== "undefined" ? window.Regie : undefined;

const NET = {
  natif: !!PONT,

  /* Réseau Wi-Fi courant. Renvoie null tant que le téléphone n'est pas associé. */
  wifi(){
    if(!PONT) return { ssid:"Démonstration", ip:"192.168.0.77", masque:"255.255.255.0",
                       passerelle:"192.168.0.1", base:"192.168.0", ok:true };
    try { return JSON.parse(PONT.wifi()); } catch(e){ return null; }
  },

  /* Balayage du sous-réseau. cb reçoit { encours, faits, total, hotes[] }. */
  scan(cb){
    if(!PONT) return simuler(cb, DEMO_RESEAU.map(r => ({
      ip:r.ip, nom:r.nom, origine:r.origine, role:r.role, ms:r.ms, ok:r.ok })), "hotes", 254);
    PONT.scanStart();
    return sonder(() => JSON.parse(PONT.scanState()), cb, 400);
  },

  /* Découverte Art-Net : ArtPoll puis collecte des ArtPollReply. */
  noeuds(cb){
    if(!PONT) return simuler(cb, DEMO_SOURCES_DMX.filter(s => s.proto === "Art-Net").map(s => ({
      ip:s.src, court:s.nom, long:s.nom, mac:"00:1F:2E:3A:4B:5C",
      ports:s.univ.map(u => ({ type:"sortie DMX", univers:u })) })), "noeuds", 1);
    PONT.artPollStart();
    return sonder(() => JSON.parse(PONT.nodesState()), cb, 600);
  },

  /* Recensement passif : tout univers Art-Net ou sACN entendu sur le réseau. */
  univers(cb){
    if(!PONT) return simuler(cb, DEMO_SOURCES_DMX.flatMap(s => s.univ.map(u => ({
      proto:s.proto, univers:u, src:s.src, nom:s.nom, prio:s.prio, hz:s.hz }))), "univers", 1);
    return sonder(() => JSON.parse(PONT.universesState()), cb, 800);
  },

  /* Écoute d'un univers. cb reçoit { proto, univers, hz, src, nom, prio, niveaux[512] }. */
  dmx(proto, univers, cb){
    if(!PONT){
      let t = 0;
      const id = setInterval(() => {
        t += 2;
        cb({ proto, univers, hz:44, src:"192.168.0.10", nom:"Pupitre lumière", prio:100,
             niveaux:demoUniverse(t), demo:true });
      }, 140);
      return () => clearInterval(id);
    }
    PONT.dmxStart(proto, univers);
    const stop = sonder(() => {
      const e = JSON.parse(PONT.dmxState());
      e.niveaux = deBase64(e.niveaux);
      return e;
    }, cb, 100);
    return () => { stop(); try { PONT.dmxStop(); } catch(e){} };
  },

  /* Sources NDI annoncées en mDNS (_ndi._tcp). */
  ndi(cb){
    if(!PONT) return simuler(cb, DEMO_NDI.map(n => ({
      nom:n.nom, machine:n.machine, ip:"192.168.0.31", port:5961,
      fmt:n.fmt, mbps:n.mbps, tally:n.tally, ok:n.ok })), "sources", 8);
    PONT.ndiStart();
    return sonder(() => JSON.parse(PONT.ndiState()), cb, 700);
  },

  /* Image d'une source NDI : flux basse qualité décodé par l'application.
     cb reçoit { etat, erreur, fourcc, l, h, aspect, cadence, ips, mbps, img } ;
     img est une data URL JPEG quand une image nouvelle est arrivée, "" sinon. */
  ndiVoir(src, cb){
    if(!PONT){
      let t = 0;
      const c = document.createElement("canvas");
      c.width = 320; c.height = 180;
      const g = c.getContext("2d");
      const id = setInterval(() => {
        t++;
        ["#fff", "#ff0", "#0ff", "#0f0", "#f0f", "#f00", "#00f", "#000"].forEach((k, i) => {
          g.fillStyle = k; g.fillRect(i * 40, 0, 40, 180);
        });
        g.fillStyle = "#888"; g.fillRect(0, (t * 4) % 180, 320, 12);
        cb({ etat:"direct", erreur:"", fourcc:"SHQ2", l:640, h:360, aspect:16/9, cadence:25,
             ips:10, mbps:1.2, img:c.toDataURL("image/jpeg", .7), demo:true });
      }, 100);
      return () => clearInterval(id);
    }
    PONT.ndiVoir(src.ip, src.port, src.nom || "");
    const stop = sonder(() => JSON.parse(PONT.ndiImage()), cb, 90);
    return () => { stop(); try { PONT.ndiFermer(); } catch(e){} };
  },

  /* Émission continue — télécommande gradateurs. trames : { univers: niveaux[512] }.
     Le natif répète les trames à 30 Hz tant qu'elles sont posées ; un objet vide
     relâche les univers, sinon les gradateurs resteraient au dernier niveau reçu. */
  emission(trames, proto, prio, cible){
    if(!PONT){ DEMO_EMISSION.trames = trames; DEMO_EMISSION.proto = proto; return false; }
    try {
      PONT.emitStart(proto || "sACN", prio || 100, cible || "");
      const o = {};
      Object.keys(trames).forEach(u => o[u] = enBase64(trames[u]));
      return PONT.emitSet(JSON.stringify(o));
    } catch(e){ return false; }
  },

  emissionArret(){
    if(!PONT){ DEMO_EMISSION.trames = {}; return false; }
    try { PONT.emitStop(); return true; } catch(e){ return false; }
  },

  emissionEtat(){
    if(!PONT) return { actif:Object.keys(DEMO_EMISSION.trames).length > 0,
                       proto:DEMO_EMISSION.proto, demo:true };
    try { return JSON.parse(PONT.emitState()); } catch(e){ return { actif:false }; }
  },

  /* Émission d'une trame Art-Net — testeur d'adresse de poche. */
  emettre(univers, niveaux, cible){
    if(!PONT) return false;
    try { return PONT.send(univers, enBase64(niveaux), cible || ""); }
    catch(e){ return false; }
  },

  /* Mise à jour de l'application. L'état suit une phase :
     repos, verification, ajour, disponible, telechargement, pret,
     autorisation, erreur — plus « demo » hors application, où il n'y a rien à
     mettre à jour. La vérification part toute seule au lancement. */
  /* Page web privée : envoi du parc et des prêts au Worker derrière
     Cloudflare Access. etat() renvoie { etat:repos|envoi|ok|erreur, message, quand }. */
  web: {
    envoyer(adresse, id, secret, corps){
      if(!PONT || !PONT.webEnvoyer) return false;
      try { PONT.webEnvoyer(adresse, id, secret, corps); return true; } catch(e){ return false; }
    },
    etat(){
      if(!PONT || !PONT.webEtat) return { etat:"demo", message:"", quand:0 };
      try { return JSON.parse(PONT.webEtat()); } catch(e){ return { etat:"erreur", message:"pont", quand:0 }; }
    }
  },

  maj: {
    suivre(cb){
      if(!PONT) return sonder(() => ({ phase:"demo", installe:0, nomInstalle:"navigateur",
                                       publie:0, nomPublie:"", recus:0, taille:0, erreur:"" }), cb, 4000);
      return sonder(() => JSON.parse(PONT.majEtat()), cb, 900);
    },
    verifier(){ if(PONT) try { PONT.majVerifier(); } catch(e){} },
    telecharger(){ if(PONT) try { PONT.majTelecharger(); } catch(e){} },
    installer(){ if(PONT) try { PONT.majInstaller(); } catch(e){} }
  },

  /* Mises à jour du Panda, par Q visualiser. Sans ordre, lit l'état.
     cb reçoit une fois { adresse, erreur, rep }. */
  panda(ip, ordre, code, cb){
    if(!PONT || !PONT.pandaDemander) return;
    const lire = () => { try { return JSON.parse(PONT.pandaEtat()); } catch(e){ return { encours:true }; } };
    const avant = lire();
    if(avant.encours){ setTimeout(() => NET.panda(ip, ordre, code, cb), 300); return; }
    PONT.pandaDemander(ip, ordre, code);
    const attendre = () => {
      const e = lire();
      if(e.encours || e.tour === avant.tour) setTimeout(attendre, 200); else cb(e);
    };
    setTimeout(attendre, 100);
  },

  /* Impression : boîte d'impression Android, qui sait enregistrer en PDF. */
  imprimer(html, nom){
    if(!PONT) return false;
    try { return PONT.imprimer(html, nom || "patch"); } catch(e){ return false; }
  },

  /* Import d'un fichier GDTF : ouvre le sélecteur puis rend les modes lus. */
  gdtf(cb, mvr){
    if(!PONT){ cb({ erreur:"disponible seulement dans l'application" }); return () => {}; }
    try { if(mvr) PONT.mvrStart(); else PONT.gdtfStart(); } catch(e){ cb({ erreur:"sélecteur indisponible" }); return () => {}; }
    let tours = 0, fini = false;
    const stop = sonder(() => JSON.parse(PONT.gdtfState()), e => {
      if(fini) return;
      if(e.pret || e.erreur){ fini = true; stop(); cb(e); }
      else if(++tours > 300){ fini = true; stop(); cb({ erreur:"délai dépassé" }); }
    }, 400);
    return stop;
  },

  /* Import d'un fichier MVR (ou de son XML) : rend { appareils, gdtf }. */
  mvr(cb){ return NET.gdtf(cb, true); },

  /* Fichiers texte (logistique). Dans l'application, les sélecteurs du
     système ; dans un navigateur, un téléchargement et un <input type=file>.
     cb reçoit { pret, texte } ou { erreur }. */
  fichier: {
    ouvrir(cb){
      if(!PONT){
        const i = document.createElement("input");
        i.type = "file";
        i.accept = ".json,.csv,.ics,.txt,application/json,text/csv,text/calendar,text/plain";
        i.onchange = () => {
          const f = i.files && i.files[0];
          if(!f){ cb({ erreur:"annulé" }); return; }
          const r = new FileReader();
          r.onload = () => cb({ pret:true, texte:String(r.result || "") });
          r.onerror = () => cb({ erreur:"lecture impossible" });
          r.readAsText(f);
        };
        i.click();
        return () => {};
      }
      try { PONT.fichierOuvrir(); } catch(e){ cb({ erreur:"sélecteur indisponible" }); return () => {}; }
      return attendreFichier(cb);
    },
    enregistrer(nom, mime, texte, cb){
      if(!PONT){
        const a = document.createElement("a");
        a.href = URL.createObjectURL(new Blob([texte], { type:mime + ";charset=utf-8" }));
        a.download = nom;
        document.body.append(a); a.click(); a.remove();
        setTimeout(() => URL.revokeObjectURL(a.href), 4000);
        cb({ pret:true });
        return () => {};
      }
      try { PONT.fichierEnregistrer(nom, mime, texte); }
      catch(e){ cb({ erreur:"sélecteur indisponible" }); return () => {}; }
      return attendreFichier(cb);
    }
  },

  /* Lecture de l'agenda du téléphone (celui de Google Agenda, Today…).
     Hors application, il n'y en a pas : null partout. */
  agendaTel: {
    dispo: !!PONT,
    autorise(){ if(!PONT) return false; try { return PONT.agendaAutorise(); } catch(e){ return false; } },
    /* cb reçoit true ou false quand Android a répondu. */
    demander(cb){
      if(!PONT){ cb(false); return () => {}; }
      try { PONT.agendaDemander(); } catch(e){ cb(false); return () => {}; }
      let fini = false, tours = 0;
      const stop = sonder(() => PONT.agendaPermission(), p => {
        if(fini) return;
        if(p === "oui" || p === "non" || ++tours > 600){ fini = true; stop(); cb(p === "oui"); }
      }, 300);
      return stop;
    },
    liste(){ if(!PONT) return null; try { return JSON.parse(PONT.agendaListe()); } catch(e){ return null; } },
    lire(ids, debut, fin){
      if(!PONT) return null;
      try { return JSON.parse(PONT.agendaLire(ids.join(","), debut, fin)); } catch(e){ return null; }
    },
    /* Écriture : ecrire rend l'identifiant du rendez-vous (0 si échec), pour
       qu'on retrouve le même la fois d'après. */
    ecritAutorise(){ if(!PONT) return false; try { return PONT.agendaEcritAutorise(); } catch(e){ return false; } },
    ecrire(cal, ev, o){
      if(!PONT) return 0;
      try { return Number(PONT.agendaEcrire(Number(cal), Number(ev) || 0, o.titre || "", o.lieu || "",
        o.note || "", o.debut, o.fin, !!o.journee)) || 0; } catch(e){ return 0; }
    },
    retirer(ev){ if(!PONT || !ev) return false; try { return PONT.agendaRetirer(Number(ev)); } catch(e){ return false; } }
  },

  /* Ouvre l'agenda du téléphone sur un rendez-vous prérempli. */
  agenda(o){
    if(!PONT) return false;
    try { return PONT.agenda(o.titre || "", o.lieu || "", o.note || "", o.debut, o.fin, !!o.journee); }
    catch(e){ return false; }
  },

  arreterTout(){ if(PONT){ try { PONT.stopAll(); } catch(e){} } }
};

/* Hors application, l'émission n'a nulle part où aller : on garde l'état pour
   que l'interface se comporte pareil, sans qu'un paquet parte. */
const DEMO_EMISSION = { trames:{}, proto:"sACN" };

/* --------------------------- utilitaires ------------------------------- */

function sonder(lire, cb, ms){
  let vivant = true;
  const tour = () => {
    if(!vivant) return;
    try { cb(lire()); } catch(e){ /* le pont n'est pas prêt : on retentera */ }
    setTimeout(tour, ms);
  };
  setTimeout(tour, 0);   // jamais synchrone : l'appelant reçoit son arrêt d'abord
  return () => { vivant = false; };
}

/* Le sélecteur de fichiers vit hors de la page : on relit l'état du pont
   jusqu'à une réponse, sans limite courte — choisir un dossier prend le temps
   qu'il faut. */
function attendreFichier(cb){
  let fini = false, tours = 0;
  const stop = sonder(() => JSON.parse(PONT.fichierEtat()), e => {
    if(fini) return;
    if(e.pret || e.erreur){ fini = true; stop(); cb(e); }
    else if(++tours > 3000){ fini = true; stop(); cb({ erreur:"délai dépassé" }); }
  }, 400);
  return stop;
}

/* Rejoue une liste par petits paquets, pour que la démo ait l'allure d'un scan. */
function simuler(cb, items, cle, total){
  let i = 0, vivant = true;
  const tour = () => {
    if(!vivant) return;
    i = Math.min(items.length, i + 2);
    const etat = { encours:i < items.length, faits:Math.round(i / items.length * total), total, demo:true };
    etat[cle] = items.slice(0, i);
    cb(etat);
    if(i < items.length) setTimeout(tour, 320);
  };
  setTimeout(tour, 200);
  return () => { vivant = false; };
}

function deBase64(b64){
  if(!b64) return new Array(512).fill(0);
  const bin = atob(b64), out = new Array(512).fill(0);
  for(let i = 0; i < Math.min(512, bin.length); i++) out[i] = bin.charCodeAt(i);
  return out;
}

function enBase64(niveaux){
  let bin = "";
  for(let i = 0; i < 512; i++) bin += String.fromCharCode(niveaux[i] || 0);
  return btoa(bin);
}
