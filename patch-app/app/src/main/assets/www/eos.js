/* ---------------------------------------------------------------------------
   Envoyer le patch vers une console ETC Eos : par fichier (ASCII USITT, que
   l'Eos importe) ou en direct par OSC (Eos.java tape les lignes de patch), et
   réveil de la console par le réseau.

   Le lien se fait par le circuit : un circuit du patch est un circuit de
   l'Eos. Un circuit qui porte plusieurs gradateurs ou appareils devient un
   circuit à plusieurs parties. Un appareil sans circuit n'a pas de place sur
   la console : il est compté à part, jamais envoyé.
--------------------------------------------------------------------------- */
const CLE_EOS = "eos.v1";
/* { ip, mac, types:{ "appareil mode":"Constructeur Modele" },
     choix:{ "appareil mode canaux":[noms possibles dans la bibliothèque ; vide : cherché, rien trouvé] },
     modeles:{ "appareil":"constructeur ⇥ modèle" }, choisi à la main dans Parc › Lier à l'Eos } */
let EOSR = null;                  // réglages, lus à la première ouverture
let EOSL = null;                  // { patch, version, t } : le patch lu dans la console
let EOSM = "", EOSE = null;       // message affiché ; état en cours (lecture, envoi)
let EOSB = null;                  // bilan du dernier envoi
let EOSPRIS = [], EOSECART = [];     // types repris de la console ; types dont le nombre de canaux ne va pas
let EOSQ = {};                    // « circuit/partie/adresse » → circuits que la console dit occuper la place
const EOS_FRAIS = 3 * 60 * 1000;  // au-delà, on relit la console avant d'écrire

function eosReg(){ return EOSR || (EOSR = { ip:"", mac:"", types:{}, choix:{}, modeles:{}, ...lireLocal(CLE_EOS, {}) }); }
const eosCle = e => e.app + "\u0001" + e.mode;
/* Ce que l'Eos accepte sans surprise : pas d'accent, pas de dièse (il valide
   la ligne), pas de retour. */
const eosTexte = s => String(s ?? "").normalize("NFD").replace(/[\u0300-\u036f]/g, "")
  .replace(/[#\r\n\t]/g, " ").replace(/[^\x20-\x7e]/g, "").replace(/ +/g, " ").trim();
const eosMot = s => eosTexte(s).replace(/[^A-Za-z0-9.+-]+/g, "_").replace(/^_+|_+$/g, "");
/* « Martin Mac Aura Standard » → ["Martin", "Mac_Aura_Standard"], la forme de
   la ligne de commande de l'Eos. */
function eosType(s){
  const m = eosTexte(s).split(" ").filter(Boolean);
  return m.length < 2 ? null : [m[0], m.slice(1).join("_")];
}
const eosNorme = s => String(s || "").toLowerCase().replace(/[^a-z0-9]/g, "");

/* Le patch vu par l'Eos : une entrée par partie de circuit. */
function eosPlan(){
  const r = { l:[], horsNumero:[], sansCircuit:appareils().filter(x => !circuitApp(x.n)).length, doubles:[] };
  const types = eosReg().types;
  parCircuit().forEach(c => {
    if(!/^\d{1,5}$/.test(c.circuit) || !+c.circuit){ r.horsNumero.push(c.circuit); return; }
    const nom = eosTexte([(P.reperes || {})[c.circuit], ...c.gradas.map(noteGrada), ...c.apps.map(x => repApp(x.n))]
      .filter(Boolean).filter((x, i, l) => l.indexOf(x) === i).join(", "));
    const parts = [
      ...c.apps.map(x => ({ u:x.u, can:x.adr, ch:x.ch, app:x.app, mode:x.mode || "", prof:profilApp(x) })),
      ...c.gradas.map(n => { const a = adrGrada(n); return a && { u:a.u, can:a.canal, ch:1, app:"", mode:"" }; }).filter(Boolean)
    ];
    parts.forEach((e, i) => r.l.push({ ...e, c:+c.circuit, p:i + 1, np:parts.length, nom,
      adr:(e.u - 1) * 512 + e.can, type:e.app ? eosType(types[eosCle(e)]) : null }));
  });
  /* Deux entrées sur les mêmes canaux : l'Eos n'en garde qu'une. On n'envoie
     que la première, et on le dit. */
  const pris = new Map();
  r.l = r.l.filter(e => {
    for(let a = e.adr; a < e.adr + e.ch; a++) if(pris.has(a)){ e.avec = pris.get(a); r.doubles.push(e); return false; }
    for(let a = e.adr; a < e.adr + e.ch; a++) pris.set(a, e.c);
    return true;
  });
  return r;
}
const eosAdr = a => a > 0 ? `${Math.floor((a - 1) / 512) + 1}/${(a - 1) % 512 + 1}` : "—";
/* Ce qui occupe la place, et pourquoi quand la console compte plus de canaux. */
const eosQui = y => `circuit ${y.c}${y.p > 1 ? " partie " + y.p : ""}${y.adr ? ` (${eosAdr(y.adr)} à ${eosAdr(y.fin)}${
  y.canaux && y.fin - y.adr + 1 > y.canaux ? `, ${y.fin - y.adr + 1} canaux sur l'Eos et ${y.canaux} dans Patch : type à vérifier` : ""})` : ""}`;
const eosNomC = e => "circuit " + e.c + (e.np > 1 ? " partie " + e.p : "");

/* ------------------------------- le fichier ------------------------------- */
/* USITT ASCII 3.0 avec les blocs de l'Eos ($Personality, $Patch), sans
   « Clear » : à l'import, c'est la console qui demande s'il faut fusionner. */
function eosAscii(plan){
  const L = ["Ident 3:0", "Manufacturer ETC", "Console Eos", "$$Format 3.20",
    "$$Title " + (eosTexte(P.nom) || "Patch"), "",
    "Set Channels " + Math.max(1, ...plan.l.map(e => e.c)), "",
    "$ParamType 1 1 Intens", ""];
  const pers = new Map();
  plan.l.forEach(e => {
    const k = eosCle(e) + "\u0001" + e.ch;
    if(pers.has(k)){ e.pers = pers.get(k); return; }
    const n = 9001 + pers.size;
    pers.set(k, n); e.pers = n;
    let t = e.app ? e.type : ["Generic", "Dimmer"];
    if(!t){
      const m = eosTexte(e.app).split(" ");
      t = [eosMot(m[0]) || "Divers", eosMot([...m.slice(1), e.mode || e.ch + "ch"].join(" ")) || "Appareil"];
    }
    /* L'intensité au Dimmer de la GDTF, au canal 1 à défaut : la même règle
       que la mise en évidence. */
    const dim = e.prof && e.prof.dim && e.prof.dim[0] <= e.ch ? e.prof.dim[0] : 1;
    L.push("$Personality " + n, "   $$Manuf " + t[0], "   $$Model " + t[1],
      "   $$Footprint " + e.ch, `   $$PersChan 1 1 ${dim} 0 0`, "");
  });
  plan.l.forEach(e => {
    L.push(`$Patch ${e.c} ${e.pers} ${e.adr} 1 ${e.p}`);
    if(e.nom) L.push("   Text " + e.nom);
    L.push("");
  });
  L.push("EndData", "");
  return L.join("\r\n");
}

/* ------------------------------- en direct -------------------------------- */
/* Compare le patch à ce que la console vient de dire. */
function eosDiff(plan, lu){
  const m = new Map(lu.map(x => [x.c + "/" + x.p, x]));
  const nous = new Set(plan.l.map(e => e.c + "/" + e.p));
  const autres = lu.filter(x => x.adr > 0 && !nous.has(x.c + "/" + x.p));
  /* Un circuit du patch, déjà à sa place, peut prendre plus de canaux sur la
     console (un autre type) et déborder sur le suivant. */
  const aNous = plan.l.map(e => ({ e, y:m.get(e.c + "/" + e.p) })).filter(q => q.y && q.y.adr === q.e.adr)
    .map(q => ({ ...q.y, canaux:q.e.ch }));
  const d = { bons:[], neufs:[], change:[], bloques:[], noms:[], nomsB:[] };
  plan.l.forEach(e => {
    const x = m.get(e.c + "/" + e.p);
    const bonType = !e.type || (x && eosNorme(x.marque + x.type) === eosNorme(e.type.join("")));
    const o = { e, x, bonType, bonne:!!x && x.adr === e.adr };
    /* L'adresse est occupée sur la console : on ne dépatche personne sans
       l'accord de Rémi, donné par le bouton « Écraser ». */
    o.par = [...autres, ...aNous].filter(y => (y.c !== e.c || y.p !== e.p) && y.adr < e.adr + e.ch && y.fin >= e.adr);
    if(!o.par.length) o.par = (EOSQ[e.c + "/" + e.p + "/" + e.adr] || []).map(c => ({ c, p:1, adr:0 }));
    const nomme = e.p === 1 && e.nom && eosTexte(x && x.nom) !== e.nom;
    if(o.bonne && bonType) d.bons.push(o);
    else if(o.par.length){ d.bloques.push(o); if(nomme) d.nomsB.push(o); return; }
    else if(!x || !x.adr) d.neufs.push(o);
    else d.change.push(o);
    if(nomme) d.noms.push(o);
  });
  return d;
}

/* Les lignes à taper. L'Eos refuse sans rien dire une adresse encore occupée :
   ce qui gêne part d'abord dans un univers libre, puis viennent les types, puis
   les adresses définitives. */
function eosLignes(d, lu, ecraser){
  const faire = ecraser ? d.bloques : [...d.neufs, ...d.change], out = [], touches = new Set();
  const nbP = new Map();
  lu.forEach(x => nbP.set(x.c, Math.max(nbP.get(x.c) || 1, x.p)));
  const qui = e => {
    const seul = e.p === 1 && (e.np === 1 || !touches.has(e.c)) && (nbP.get(e.c) || 1) === 1;
    touches.add(e.c);
    return "Chan " + e.c + (seul ? "" : " Part " + e.p);
  };
  const haut = Math.max(0, ...lu.map(x => x.fin), ...faire.map(o => o.e.adr + o.e.ch));
  let libre = Math.ceil(haut / 512) * 512 + 1;
  faire.forEach(o => {
    if(!o.x || !o.x.adr) return;
    const gene = !o.bonType || faire.some(q => q !== o && q.e.adr <= o.x.fin && q.e.adr + q.e.ch > o.x.adr);
    if(!gene) return;
    out.push({ cmd:qui(o.e), c:o.e.c, p:o.e.p, adr:libre });
    o.parti = true;
    libre += 512;
  });
  faire.forEach(o => { if(!o.bonType) out.push({ cmd:qui(o.e), c:o.e.c, p:o.e.p, type:o.e.type.join(" ") }); });
  faire.forEach(o => { if(!o.bonne || o.parti) out.push({ cmd:qui(o.e), c:o.e.c, p:o.e.p, adr:o.e.adr,
    ...(ecraser ? { ecrase:o.par.map(y => y.c) } : {}) }); });
  (ecraser ? d.nomsB : d.noms).forEach(o => out.push({ osc:`/eos/set/patch/${o.e.c}/label`, texte:o.e.nom }));
  return out;
}

/* Le type choisi à la main sur la console, pour un seul circuit, vaut pour
   tous les appareils du même type et du même mode : le nom exact de la
   bibliothèque est là, personne n'a à le recopier. Un nom saisi mais que la
   console ne porte nulle part lui cède la place. */
const eosDimmer = x => !x.type || /dimmer/i.test(x.type);
function eosApprendre(lu){
  const R = eosReg(), m = new Map(lu.map(x => [x.c + "/" + x.p, x])), pris = [];
  const connus = new Set(lu.map(x => eosNorme(x.marque + x.type)));
  EOSECART = [];
  eosPlan().l.forEach(e => {
    const x = m.get(e.c + "/" + e.p);
    if(!e.app || !x || !x.adr || eosDimmer(x) || (e.type && connus.has(eosNorme(e.type.join(""))))) return;
    const n = x.fin - x.adr + 1, k = eosCle(e);
    if(n !== e.ch){ EOSECART.push({ e, x, n }); return; }
    if(pris.some(q => q.k === k)) return;
    const mot = s => eosTexte(s).replace(/ /g, "_");
    pris.push({ k, e, nom:mot(x.marque) + " " + mot(x.type) });
  });
  pris.forEach(q => { R.types[q.k] = q.nom; });
  if(pris.length) ecrireLocal(CLE_EOS, R);
  EOSECART = EOSECART.filter(q => !R.types[eosCle(q.e)]);
  EOSPRIS = pris;
}
/* ---------------------- la bibliothèque de l'Eos -------------------------- */
/* Biblio.java lit les noms sur le site d'ETC : une ligne par modèle,
   « constructeur ⇥ modèle ⇥ nom:canaux ⇥ … ». On y cherche les appareils du
   patch et du Parc une fois pour toutes, tant qu'il y a internet : sur le
   plateau, les noms sont déjà là. Un nom n'est posé d'office que s'il ne reste
   aucun doute ; sinon les possibles sont gardés, et on touche le bon. */
let EOSBI = null, EOSBM = "";     // lecture en cours ; ce qu'elle a donné
const eosMots = s => eosTexte(s).toLowerCase().match(/[a-z]+|\d+/g) || [];
const EOS_VIDES = new Set(["professional", "lighting", "light", "robin", "mac", "led", "moving", "head"]);
const EOS_MUETS = new Set(["professional", "robin", "mac"]);   // ce qu'on omet sans changer d'appareil
const eosCleB = (app, mode, ch) => app + "\u0001" + mode + "\u0001" + ch;

function eosLireNoms(texte){
  const m = new Map();
  texte.split("\n").forEach(l => {
    const [marque, modele, ...modes] = l.split("\t"), k = eosCleMarque(marque);
    if(!m.has(k)) m.set(k, []);
    m.get(k).push({ marque, modele, modes:modes.map(x => { const i = x.lastIndexOf(":"); return { nom:x.slice(0, i), ch:+x.slice(i + 1) }; }) });
  });
  return m;
}
const eosCleMarque = m => eosNorme(m).replace(/^etcfixtures$/, "etc");
/* L'appareil vu par la bibliothèque : sa marque, et les mots du modèle. */
function eosVoulu(bib, app){
  /* ETC abrège les siens : « Source Four LED Series 2 » y est « S4_LED_S2 ». */
  if(/^etc\b.*\bled\b/i.test(app)) app = app.replace(/source\s*(four|4)/i, "S4").replace(/series\s*(\d)/i, "S$1");
  const na = eosNorme(app), net = eosTexte(app);
  let k = "", i = 0, n = 0;
  for(const x of bib.keys()) if(x.length > k.length && na.startsWith(x)) k = x;
  /* La marque retirée, lettre à lettre : « Clay Paky » vaut « Clay_Paky ». */
  while(n < k.length && i < net.length) if(eosNorme(net[i++])) n++;
  const mots = eosMots(net.slice(i));
  return { k, mots, forts:mots.filter(x => !EOS_VIDES.has(x)), colle:eosNorme(net.slice(i)) };
}
/* Ce que le modèle de l'Eos a de moins et de plus que le nôtre : « Esprite
   PC » n'est pas « Esprite ». */
function eosEcart(v, modele, mm){
  const cm = eosNorme(modele), eux = eosMots(modele);
  return { manque:cm.includes(v.colle) ? 0 : v.forts.filter(w => !eux.includes(w)).length,
    plus:cm === v.colle ? 0 : eux.filter(w => !v.mots.includes(w) && !EOS_MUETS.has(w) && !mm.includes(w)
      && !(w === "b" && /(8|16)b/i.test(modele)) && !(/^(8|16)$/.test(w) && new RegExp(w + "b", "i").test(modele))).length };
}
/* Les modèles qui ressemblent à cet appareil, quel que soit le nombre de
   canaux, du plus au moins proche. */
function eosModeles(bib, app, chs){
  const v = eosVoulu(bib, app);
  if(!v.k || !v.colle) return [];
  return bib.get(v.k).map(x => { const e = eosEcart(v, x.modele, []);
    return { x, manque:e.manque, plus:e.plus, n:e.manque * 20 + e.plus * 10 - chs.filter(c => x.modes.some(o => o.ch === c)).length }; })
    .filter(o => !o.manque || (o.manque < v.forts.length && o.manque <= v.forts.length / 3))
    .sort((a, b) => a.n - b.n || a.x.modele.length - b.x.modele.length).slice(0, 8);
}
/* Rend { sur, noms } : le nom certain s'il y en a un, et les possibles du
   plus au moins ressemblant. */
function eosChercher(bib, app, mode, ch, force){
  const v = eosVoulu(bib, app), [fm, fo] = (force || "").split("\t"), kf = force ? eosCleMarque(fm) : v.k;
  if(!bib.has(kf)) return { sur:"", noms:[] };
  const mm = eosMots(mode), num = (/\bm(?:ode)?[ _.-]*(\d+)\b/i.exec(eosTexte(mode)) || /^\s*(\d+)\s*$/.exec(mode) || [])[1];
  const l = [];
  bib.get(kf).forEach(x => {
    if(force ? x.modele !== fo : !v.colle) return;
    const eux = eosMots(x.modele), e = force ? { manque:0, plus:0 } : eosEcart(v, x.modele, mm);
    x.modes.forEach(o => {
      if(o.ch !== ch) return;
      const tous = eosMots(o.nom);
      /* Ce qui manque au modèle peut être dans le nom du mode. */
      const manque = e.manque && (eosNorme(o.nom).includes(v.colle) ? 0 : v.forts.filter(w => !tous.includes(w)).length), plus = e.plus;
      if(manque && (manque === v.forts.length || manque > v.forts.length / 3)) return;
      const reste = tous.slice(eux.length);
      const mn = (/(?:^|_)M(?:ode_?)?(\d+)(?:_|$)/i.exec(o.nom) || [])[1];
      const mc = /_MC\d*$/.test(o.nom);       // la version à plusieurs cellules, une par partie de circuit
      /* Notre mode porte le nom d'un autre mode du même modèle : à confirmer. */
      const contre = (num && mn && num !== mn) || mm.some(w => w.length > 2 && w !== "bit" && w !== "mode" && !tous.includes(w)
        && x.modes.some(y => eosMots(y.nom).includes(w)));
      const inexplique = reste.filter(w => !mm.includes(w)).length;
      l.push({ nom:x.marque + " " + o.nom, mc, exact:!manque && !plus, contre, juste:!inexplique && reste.length > 0,
        n:manque * 20 + plus * 10 + (mc ? 8 : 0) + (num && mn ? (num === mn ? -5 : 5) : 0)
          + inexplique - mm.filter(w => reste.includes(w)).length });
    });
  });
  l.sort((a, b) => a.n - b.n || a.nom.length - b.nom.length);
  const ex = l.filter(x => x.exact && !x.mc);
  const sur = ex.length && l[0] === ex[0] && !ex[0].contre && (ex.length === 1 || ex[1].n - ex[0].n >= 5
    || (ex[0].juste && !ex.some((x, i) => i && x.juste))) ? ex[0].nom : "";
  return { sur, noms:l.slice(0, 6).map(x => x.nom) };
}
/* Le patch ouvert et tous les modes du Parc. */
function eosTousModes(){
  const m = new Map(), poser = (app, mode, ch) => { if(app && ch > 0) m.set(eosCleB(app, mode, ch), { app, mode, ch }); };
  eosPlan().l.forEach(e => poser(e.app, e.mode, e.ch));
  PROJECTEURS.forEach(p => (BIB[cleApp(p)] || []).forEach(o => poser(cleApp(p), o.nom || "", o.ch)));
  return [...m.values()];
}
/* `tout` refait la recherche ; sinon seuls les appareils jamais cherchés. */
function eosConcorder(bib, tout){
  const R = eosReg(), r = { poses:0, choix:0, rien:0 };
  if(tout) R.choix = {};
  let bouge = !!tout;
  eosTousModes().forEach(e => {
    const k = eosCleB(e.app, e.mode, e.ch);
    if(R.types[eosCle(e)] || R.choix[k]) return;
    const q = eosChercher(bib, e.app, e.mode, e.ch, R.modeles[e.app]);
    if(q.sur){ R.types[eosCle(e)] = q.sur; r.poses++; }
    else { R.choix[k] = q.noms; if(q.noms.length) r.choix++; else r.rien++; }
    bouge = true;
  });
  if(bouge) ecrireLocal(CLE_EOS, R);
  return r;
}

/* Les noms lus restent dans l'appareil (IndexedDB : 2 Mo, trop pour le
   stockage de la page) : on peut chercher un type sans internet. */
let EOSBIB = null;                // Map marque → modèles, une fois lue
function eosBase(mode, faire, cb){
  let fini = false;
  const dire = x => { if(!fini){ fini = true; cb(x); } };
  try {
    const q = indexedDB.open("eos", 1);
    q.onupgradeneeded = () => q.result.createObjectStore("b");
    q.onerror = () => dire(null);
    q.onsuccess = () => {
      const db = q.result, t = db.transaction("b", mode), o = faire(t.objectStore("b"));
      t.oncomplete = () => { dire(o.result); db.close(); };
      t.onerror = t.onabort = () => { dire(null); db.close(); };
    };
  } catch(e){ dire(null); }
}
let EOSBIBQ = false;              // le stockage a déjà été regardé
function eosCharger(cb){
  if(EOSBIB || EOSBIBQ) return;
  EOSBIBQ = true;
  eosBase("readonly", o => o.get("noms"), t => { if(t && !EOSBIB){ EOSBIB = eosLireNoms(t); cb(); } });
}
function eosPeindre(){
  if(VOLET === "eos") majVoletEos();
  else if(S.route.v === "peos") render();
}
function eosBiblio(){
  EOSBM = "";
  if(!eosAppel("eosBiblio")){ EOSBM = "Disponible seulement dans l'application à jour."; eosPeindre(); return; }
  EOSBI = "Lecture de la bibliothèque…";
  const stop = sonder(() => JSON.parse(PONT.eosBiblioEtat()), e => {
    if(e.etat === "lecture"){
      EOSBI = `Lecture de la bibliothèque…${e.taille ? ` ${Math.round(e.recus / e.taille * 100)} %` : ""}`;
      const z = document.querySelector(".eos-bi");
      if(z) z.textContent = EOSBI;
      return;
    }
    stop();
    EOSBI = null;
    if(e.etat === "fini"){
      const noms = PONT.eosBiblioNoms();
      EOSBIB = eosLireNoms(noms);
      eosBase("readwrite", o => o.put(noms, "noms"), () => {});
      const r = eosConcorder(EOSBIB, true);
      EOSBM = `Bibliothèque ${e.version} : ${pl(r.poses, "type trouvé", "types trouvés")}${r.choix ? `, ${r.choix} à choisir` : ""}${
        r.rien ? `, ${r.rien} sans équivalent` : ""} (patch et Parc).`;
    } else EOSBM = "Échec : " + (e.message || "pas de réponse") + ". Il faut internet, en Wi-Fi ou en 4G.";
    eosPeindre();
  }, 300);
  eosPeindre();
}

/* --------------------------- Parc › Lier à l'Eos -------------------------- */
/* Chaque mode GDTF du Parc en face de son type dans la bibliothèque. Le modèle
   de l'Eos se choisit une fois pour l'appareil : ses modes suivent, au nombre
   de canaux et au numéro. */
const PEOS = { f:null, ouvert:"", choix:"", q:"", tous:false };
const peosModes = p => (BIB[cleApp(p)] || []).filter(m => !m.demo && m.ch > 0 && (PEOS.tous || aProfil(m)));
const peosType = (p, m) => eosReg().types[eosCle({ app:cleApp(p), mode:m.nom || "" })] || "";
const peosPossibles = (p, m) => (eosReg().choix || {})[eosCleB(cleApp(p), m.nom || "", m.ch)];
const eosLisible = n => String(n).replace(/_/g, " ");
function peosCompte(){
  let n = 0, l = 0;
  PROJECTEURS.forEach(p => peosModes(p).forEach(m => { n++; if(peosType(p, m)) l++; }));
  return l + "/" + n;
}
/* Change le modèle de l'appareil : les liens pris dans un autre modèle tombent. */
function peosModele(p, x){
  const R = eosReg(), app = cleApp(p), ici = new Set(x.modes.map(o => x.marque + " " + o.nom));
  R.modeles[app] = x.marque + "\t" + x.modele;
  (BIB[app] || []).forEach(m => {
    const k = eosCle({ app, mode:m.nom || "" });
    if(R.types[k] && !ici.has(R.types[k])) delete R.types[k];
    delete R.choix[eosCleB(app, m.nom || "", m.ch)];
  });
  eosConcorder(EOSBIB);
  ecrireLocal(CLE_EOS, R);
}
/* Le modèle affiché : choisi à la main, celui d'un mode déjà lié, ou le seul
   qui porte le même nom. */
function peosTrouve(p, modes){
  const R = eosReg(), app = cleApp(p), f = R.modeles[app];
  const dans = (marque, ok) => (EOSBIB.get(eosCleMarque(marque)) || []).find(ok);
  if(f){ const [a, b] = f.split("\t"); return dans(a, x => x.modele === b) || null; }
  for(const m of modes){
    const t = peosType(p, m);
    const x = t && dans(t.split(" ")[0], y => y.modes.some(o => y.marque + " " + o.nom === t));
    if(x) return x;
  }
  const l = eosModeles(EOSBIB, app, modes.map(m => m.ch));
  return l.length && !l[0].manque && !l[0].plus ? l[0].x : null;
}
function vPeos(){
  const d = el("div"), R = eosReg();
  d.append(bar("Lier à l'Eos", peosCompte(), () => retour({ v:"parc" })));
  eosCharger(() => { if(S.route.v === "peos") render(); });
  if(EOSBIB && !EOSBI) eosConcorder(EOSBIB);      // les projecteurs ajoutés depuis
  if(EOSBI) d.append(el("p", "muted eos-bi", EOSBI));
  else {
    const b = el("button", EOSBIB ? "pill" : "act", EOSBIB ? "Mettre à jour la bibliothèque Eos" : "Lire la bibliothèque Eos (6 Mo, internet)");
    b.style.cssText = "width:100%;margin-bottom:10px";
    b.onclick = () => { toucher(); eosBiblio(); };
    d.append(b);
  }
  if(EOSBM) d.append(el("p", "muted", esc(EOSBM)));
  const tous = PROJECTEURS.map(p => {
    const modes = peosModes(p), lies = modes.filter(m => peosType(p, m)).length;
    return { p, modes, lies };
  }).filter(o => o.modes.length);
  const sans = PROJECTEURS.filter(p => (BIB[cleApp(p)] || []).some(m => !m.demo && !aProfil(m))).length;
  if(S.qs.peos == null) S.qs.peos = "";
  d.append(recherche("peos", "Spiider, Robe…"));
  d.append(bandeau(["À lier", "Liés"], PEOS.f, v => { PEOS.f = v; render(); }));
  const q = plat(S.qs.peos);
  const l = tous.filter(o => plat(cleApp(o.p)).includes(q)
    && (!PEOS.f || (PEOS.f === "Liés" ? o.lies === o.modes.length : o.lies < o.modes.length)));
  const z = el("div", "rowlist");
  l.forEach(o => z.append(peosCarte(o)));
  d.append(l.length ? z : el("p", "vide", tous.length ? "Aucun projecteur ne correspond."
    : "Aucun projecteur du Parc n'a de profil GDTF. En importer un dans la fiche du projecteur."));
  if(sans || PEOS.tous){
    const b = el("button", "pill", PEOS.tous ? "Seulement les modes avec GDTF" : "Montrer aussi les modes sans GDTF");
    b.style.cssText = "width:100%;margin-top:12px";
    b.onclick = () => { PEOS.tous = !PEOS.tous; render(); };
    d.append(b);
  }
  return d;
}
function peosCarte({ p, modes, lies }){
  const app = cleApp(p), R = eosReg(), c = el("details", "card peos");
  c.open = PEOS.ouvert === app;
  c.innerHTML = `<summary><b>${esc(p.nom)}<small>${esc(p.marque)}</small></b><span${lies < modes.length ? ' class="ko"' : ""}>${
    lies}/${modes.length} lié${lies > 1 ? "s" : ""}</span></summary>`;
  c.querySelector("summary").onclick = e => {
    e.preventDefault(); toucher();
    PEOS.ouvert = c.open ? "" : app; PEOS.choix = ""; PEOS.q = "";
    render();
  };
  if(!c.open) return c;
  const face = (g, dr, cl, k) => {
    const r = el("div", "face"), b = el("button", cl, dr);
    r.append(el("div", null, g), b);
    b.setAttribute("aria-expanded", String(PEOS.choix === k));
    b.onclick = () => { toucher(); PEOS.choix = PEOS.choix === k ? "" : k; PEOS.q = ""; render(); };
    return r;
  };
  const fait = () => { PEOS.choix = ""; PEOS.q = ""; ecrireLocal(CLE_EOS, R); render(); };
  const liste = (noms, prendre) => noms.map(n => { const b = el("button", null, esc(n.t) + (n.s ? ` <small>${esc(n.s)}</small>` : ""));
    b.onclick = () => { toucher(); prendre(n); }; return b; });
  c.append(el("div", "face tetes", "<div>Parc</div><div>Bibliothèque Eos</div>"));
  const x = EOSBIB && peosTrouve(p, modes);
  if(EOSBIB){
    c.append(face("Modèle", x ? esc(eosLisible(x.modele)) + `<small>${esc(eosLisible(x.marque))}</small>` : "Choisir le modèle",
      x ? "lie" : "non", "modele"));
    if(PEOS.choix === "modele") c.append(peosChercheModele(p, modes, fait, liste));
  }
  modes.forEach((m, i) => {
    const t = peosType(p, m), l = peosPossibles(p, m), k = "m" + i;
    c.append(face(`${esc(m.nom || "Sans nom")}<small>${m.ch} ch${aProfil(m) ? "" : " · sans GDTF"}</small>`,
      t ? esc(eosLisible(t.slice(t.indexOf(" ") + 1))) : l && l.length ? `À choisir · ${l.length}` : l ? "Pas trouvé" : "Pas encore cherché",
      t ? "lie" : "non", k));
    if(PEOS.choix !== k) return;
    const z = el("div", "choix"), cle = eosCle({ app, mode:m.nom || "" });
    /* Le modèle d'abord : au même nombre de canaux, sinon la console décalerait tout. */
    const noms = [...new Set([...(x ? x.modes.filter(o => o.ch === m.ch).map(o => x.marque + " " + o.nom) : []), ...(l || [])])].filter(n => n !== t);
    z.append(...liste(noms.map(n => ({ n, t:eosLisible(n) })), n => { R.types[cle] = n.n; fait(); }));
    if(!noms.length && !t) z.append(el("p", "muted", x
      ? `${esc(eosLisible(x.modele))} n'a aucun mode à ${m.ch} canaux sur l'Eos (${[...new Set(x.modes.map(o => o.ch))].sort((a, b) => a - b).join(", ")}).`
      : EOSBIB ? "Choisir d'abord le modèle, au-dessus." : "Lire d'abord la bibliothèque, en haut."));
    if(t) z.append(...liste([{ t:"Retirer le lien" }], () => {
      delete R.types[cle];
      R.choix[eosCleB(app, m.nom || "", m.ch)] = [t, ...(l || []).filter(n => n !== t)];
      fait();
    }));
    c.append(z);
  });
  return c;
}
function peosChercheModele(p, modes, fait, liste){
  const z = el("div", "choix"), chs = modes.map(m => m.ch), res = el("div", "choix");
  res.style.cssText = "margin:0;padding:0;border:0";
  const f = el("div", "f", `<input data-focus="peos-m" value="${esc(PEOS.q)}" placeholder="Chercher dans toute la bibliothèque" autocomplete="off" aria-label="Chercher un modèle Eos">`);
  const peindre = () => {
    const q = plat(PEOS.q).split(/[^a-z0-9]+/).filter(Boolean);
    let l = [];
    if(q.join("").length > 1){
      for(const v of EOSBIB.values()) for(const x of v){
        const n = plat(x.marque + " " + x.modele);
        if(q.every(w => n.includes(w))) l.push(x);
      }
      l.sort((a, b) => a.modele.length - b.modele.length);
    } else l = eosModeles(EOSBIB, cleApp(p), chs).map(o => o.x);
    res.replaceChildren(...liste(l.slice(0, 20).map(x => {
      const n = chs.filter(c => x.modes.some(o => o.ch === c)).length;
      return { x, t:eosLisible(x.marque + " " + x.modele), s:`${n}/${chs.length} modes au même nombre de canaux` };
    }), n => { peosModele(p, n.x); fait(); }));
    if(!l.length) res.append(el("p", "muted", "Aucun modèle de ce nom."));
  };
  f.querySelector("input").oninput = e => { PEOS.q = e.target.value; peindre(); };
  peindre();
  z.append(f, res);
  return z;
}

/* Les types du patch que l'Eos recevra en gradateur, faute de nom. */
function eosSansType(plan){
  const t = new Map();
  plan.l.forEach(e => {
    if(!e.app || e.type) return;
    const k = eosCle(e);
    if(!t.has(k)) t.set(k, { e, cs:[] });
    t.get(k).cs.push(e.c);
  });
  return [...t.values()];
}
const eosNomT = e => courtNom(e.app) + (e.mode ? " " + e.mode : "");

function eosAppel(nom, ...args){
  if(!PONT || !PONT[nom]) return false;
  try { PONT[nom](...args); return true; } catch(e){ return false; }
}
function eosSuivre(quand){
  const stop = sonder(() => JSON.parse(PONT.eosEtat()), e => {
    if(e.etat === "lecture" || e.etat === "envoi"){
      EOSE = e.etat;
      const z = volet && VOLET === "eos" && volet.querySelector(".eos-av");
      if(z) z.textContent = eosAvance(e);
      return;
    }
    stop();
    EOSE = null;
    quand(e);
    if(VOLET === "eos") majVoletEos();
  }, 250);
}
const eosAvance = e => e.etat === "envoi"
  ? (e.fait < e.total ? `Écriture ${e.fait} / ${e.total}…` : "Vérification dans la console…")
  : `Lecture du patch de la console${e.total ? ` ${e.fait} / ${e.total}` : ""}…`;

function eosLire(){
  const ip = eosReg().ip.trim();
  if(!ip){ EOSM = "Saisir d'abord l'adresse IP de la console."; majVoletEos(); return; }
  EOSM = ""; EOSB = null; EOSL = null; EOSQ = {}; EOSPRIS = []; EOSECART = [];
  if(!eosAppel("eosLire", ip)){ EOSM = "Disponible seulement dans l'application à jour."; majVoletEos(); return; }
  EOSE = "lecture";
  eosSuivre(e => {
    if(e.etat === "lu"){ EOSL = { patch:e.patch, version:e.version, t:Date.now(), ip }; eosApprendre(e.patch); }
    else EOSM = "Échec : " + (e.message || "pas de réponse");
  });
  majVoletEos();
}

function eosEcrire(ecraser){
  const ip = eosReg().ip.trim();
  if(!EOSL || EOSL.ip !== ip || Date.now() - EOSL.t > EOS_FRAIS){
    EOSL = null; EOSM = "La lecture de la console date : relire avant d'écrire."; majVoletEos(); return;
  }
  /* Tout est recalculé ici : le patch a pu bouger depuis l'affichage. */
  const plan = eosPlan(), sans = eosSansType(plan);
  const d = eosDiff(plan, EOSL.patch), lignes = eosLignes(d, EOSL.patch, ecraser);
  if(!lignes.length){ majVoletEos(); return; }
  if(ecraser){
    const l = d.bloques.map(o => `${eosNomC(o.e)} prend ${eosAdr(o.e.adr)}, dépatché : ${o.par.map(eosQui).join(", ")}`);
    if(!confirm(`Écraser dans l'Eos ${ip} ?\n\n${l.slice(0, 12).join("\n")}${l.length > 12 ? `\n… et ${l.length - 12} de plus` : ""
      }\n\nPatch ne peut pas revenir en arrière : enregistrer la conduite sur l'Eos avant.`)) return;
  } else if(!confirm(`Écrire dans l'Eos ${ip} ?\n\n${pl(d.neufs.length, "ajout")}, ${pl(d.change.length, "circuit modifié", "circuits modifiés")}, ${
    pl(d.noms.length, "label")}.${
    sans.length ? `\n\n⚠ En simple gradateur, faute de type : ${sans.map(t => `${eosNomT(t.e)} (${pl(t.cs.length, "appareil")})`).join(", ")}.` : ""}\n\nLa conduite ouverte sur la console est modifiée, et Patch ne peut pas revenir en arrière : l'enregistrer sur l'Eos avant.`)) return;
  EOSM = ""; EOSB = null;
  if(!eosAppel("eosEnvoyer", ip, JSON.stringify(lignes))){ EOSM = "Envoi impossible depuis cette version."; majVoletEos(); return; }
  EOSE = "envoi"; EOSPRIS = [];
  EOSL = null;
  eosSuivre(e => {
    if(e.etat !== "fini"){ EOSM = "Arrêté : " + (e.message || "pas de réponse") + " Relire la console pour voir où elle en est."; return; }
    EOSL = { patch:e.patch, version:e.version, t:Date.now(), ip };
    EOSQ = {};
    (e.erreurs || []).filter(q => q.question && q.adr).forEach(q => {
      const suite = q.reponse.slice(q.reponse.lastIndexOf(String(q.adr)) + String(q.adr).length);
      const n = suite.match(/\d+/);
      if(n) EOSQ[q.c + "/" + q.p + "/" + q.adr] = [+n[0]];
    });
    const r = eosDiff(eosPlan(), e.patch);
    EOSB = { bons:r.bons.length, reste:[...r.neufs, ...r.change], pris:r.bloques.length,
      erreurs:(e.erreurs || []).filter(q => !q.question) };
  });
  majVoletEos();
}

function eosReveiller(b){
  const mac = eosReg().mac.trim();
  if(!/^([0-9a-f]{2}[\s:.-]?){5}[0-9a-f]{2}$/i.test(mac)){ b.textContent = "Adresse MAC à 12 caractères"; return; }
  if(!eosAppel("eosReveiller", mac)){ b.textContent = "Dans l'application seulement"; return; }
  b.textContent = "Envoi…";
  const stop = sonder(() => JSON.parse(PONT.eosEtat()).reveil, r => {
    if(r === "envoi") return;
    stop();
    b.textContent = r === "ok" ? "Réveil envoyé" : "Échec : " + r;
  }, 200);
}

/* -------------------------------- le volet -------------------------------- */
function eosExporter(b){
  const plan = eosPlan();
  /* « octet-stream » : avec text/plain, Android ajoute .txt au nom. */
  NET.fichier.enregistrer(eosMot(P.nom || "Patch").slice(0, 40) + "_Eos.asc", "application/octet-stream", eosAscii(plan),
    r => { b.textContent = r.erreur ? "Échec : " + r.erreur : "Fichier enregistré"; });
}

function eosListe(titre, l, dire, rouge){
  if(!l.length) return "";
  const vus = l.slice(0, 12);
  return `<p class="aide"${rouge ? ' style="color:var(--ko)"' : ""}><b>${esc(titre)}</b><br>${vus.map(o => esc(dire(o))).join("<br>")}${
    l.length > vus.length ? `<br>… et ${l.length - vus.length} de plus` : ""}</p>`;
}

function majVoletEos(){
  const c = volet.querySelector(".corps"), R = eosReg(), plan = eosPlan();
  volet.querySelector(".tete h3").textContent = "Vers l'Eos";
  volet.querySelector(".tete .cpt").textContent = pl(new Set(plan.l.map(e => e.c)).size, "circuit");
  const d = el("div");
  const garder = () => ecrireLocal(CLE_EOS, R);
  const champ = (id, lab, cle, ph) => {
    const f = el("div", "f", `<label for="${id}">${lab}</label>
      <input id="${id}" autocomplete="off" autocapitalize="off" spellcheck="false" value="${esc(R[cle])}" placeholder="${ph}">`);
    f.querySelector("input").oninput = e => { R[cle] = e.target.value; garder(); };
    return f;
  };
  const bouton = (t, sec, f) => { const b = el("button", "act" + (sec ? " sec" : ""), t); b.onclick = () => f(b); return b; };

  if(plan.sansCircuit || plan.horsNumero.length || plan.doubles.length)
    d.insertAdjacentHTML("beforeend", `<p class="aide" style="color:var(--ko)">Non envoyés : ${[
      plan.sansCircuit && pl(plan.sansCircuit, "appareil") + " sans circuit",
      plan.horsNumero.length && "circuits sans numéro valable (" + esc(plan.horsNumero.slice(0, 5).join(", ")) + ")",
      plan.doubles.length && plan.doubles.slice(0, 5).map(e => `${eosNomC(e)} en ${eosAdr(e.adr)}, déjà pris par le ${e.avec}`).join(", ")
    ].filter(Boolean).join(" · ")}.</p>`);

  /* Les types : sans nom de bibliothèque, l'Eos ne peut pas deviner. */
  const types = new Map();
  plan.l.forEach(e => { if(e.app) types.set(eosCle(e), e); });
  if(types.size){
    const sans = eosSansType(plan), manque = sans.length;
    if(manque) d.insertAdjacentHTML("beforeend", eosListe("Partent en simple gradateur, faute de type", sans,
      t => `${eosNomT(t.e)} · ${t.e.ch} ch · circuit${t.cs.length > 1 ? "s" : ""} ${t.cs.slice(0, 8).join(", ")}${t.cs.length > 8 ? "…" : ""}`, true)
      + `<p class="aide">Chercher d'abord dans la bibliothèque ci-dessous. Si rien ne convient : sur l'Eos, dans Patch, donner le bon type à un seul circuit de chaque ligne (par exemple le ${
        sans[0].cs[0]}), puis lire la console ici : Patch reprend ce type et le pose sur les autres.</p>`);
    d.insertAdjacentHTML("beforeend", eosListe("Mode différent sur l'Eos", EOSECART, q => `${eosNomC(q.e)} : ${q.x.marque} ${q.x.type}, ${
      q.n} canaux sur l'Eos, ${q.e.ch} dans Patch`, true)
      + eosListe("Types repris de la console", EOSPRIS, q => `${eosNomT(q.e)} : ${q.nom}`));
    if(EOSBI) d.append(el("p", "aide eos-bi", EOSBI));
    else if(manque) d.append(bouton("Trouver les types dans la bibliothèque Eos", false, eosBiblio));
    if(EOSBM) d.append(el("p", "aide", esc(EOSBM)));
    if(PROJECTEURS.length) d.append(bouton("Lier les projecteurs du Parc à l'Eos", true, () => { fermerVolet(true); go({ v:"peos" }); }));
    sans.forEach(t => {
      const l = (R.choix || {})[eosCleB(t.e.app, t.e.mode, t.e.ch)];
      if(!l || !l.length || EOSBI) return;
      d.append(el("p", "aide", `<b>${esc(eosNomT(t.e))} · ${t.e.ch} ch</b> : toucher le bon type`));
      l.forEach(n => d.append(bouton(esc(n.replace(/_/g, " ")), true, () => { R.types[eosCle(t.e)] = n; garder(); majVoletEos(); })));
    });
    const dt = el("details", "eos-types", `<summary>Types dans la bibliothèque Eos${manque ? ` · ${manque} à nommer` : ""}</summary>
      <p class="aide">À saisir seulement si on connaît le nom exact : constructeur puis modèle, « Martin Mac_Aura_Standard ».</p>
      <datalist id="eos-dl">${[...new Set(((EOSL && EOSL.patch) || []).filter(x => x.marque && x.type)
        .map(x => eosMot(x.marque) + " " + eosMot(x.type)))].map(t => `<option value="${esc(t)}">`).join("")}</datalist>`);
    dt.open = !!volet.dataset.types;
    dt.ontoggle = () => { if(dt.open) volet.dataset.types = "1"; else delete volet.dataset.types; };
    types.forEach((e, k) => {
      const f = el("div", "f", `<label>${esc(courtNom(e.app))} · ${esc(e.mode || "mode ?")} · ${e.ch} ch</label>
        <input list="eos-dl" autocomplete="off" autocapitalize="off" spellcheck="false" value="${esc(R.types[k] || "")}" placeholder="Constructeur Modèle_mode">`);
      const i = f.querySelector("input");
      i.setAttribute("aria-label", "Nom dans l'Eos de " + e.app + " " + e.mode);
      i.oninput = () => { const v = i.value.trim(); if(v) R.types[k] = v; else delete R.types[k]; garder(); };
      i.onchange = () => { if(!EOSE) majVoletEos(); };
      dt.append(f);
    });
    d.append(dt);
  }

  d.insertAdjacentHTML("beforeend", "<h5>Par fichier</h5>");
  const fic = bouton("Exporter pour l'Eos (.asc)", false, eosExporter);
  fic.disabled = !plan.l.length;
  d.append(fic, aideRepliee("Copier le fichier sur une clé USB, puis sur l'Eos : File > Import > USITT ASCII. "
    + "Cocher « Merge Data » pour garder la conduite ouverte : sans cela, l'import la remplace. "
    + "« Import as Library Fixtures » cherche les types dans la bibliothèque de l'Eos, « Custom » reprend ceux du fichier, qui n'ont que l'intensité."));

  d.insertAdjacentHTML("beforeend", "<h5>En direct par le réseau</h5>");
  const ip = champ("eos-ip", "Adresse IP de la console", "ip", "10.101.90.101");
  ip.querySelector("input").inputMode = "url";
  d.append(ip);
  if(EOSE){
    d.append(el("p", "aide eos-av", "En cours…"), bouton("Arrêter", true, b => { eosAppel("eosAnnuler"); b.textContent = "Arrêt…"; }));
  } else {
    d.append(bouton(EOSL ? "Relire la console" : "Lire le patch de la console", !!EOSL, eosLire));
    if(EOSM) d.insertAdjacentHTML("beforeend", `<p class="aide" style="color:var(--ko)">${esc(EOSM)}</p>`);
    if(EOSB) d.insertAdjacentHTML("beforeend", `<p class="aide"><b>${EOSB.reste.length || EOSB.pris ? "Envoyé en partie" : "Envoyé et vérifié"}</b> : ${
      pl(EOSB.bons, "adresse")} en place dans la console.</p>`
      + eosListe("Pas passés", EOSB.reste, o => `${eosNomC(o.e)} : ${o.bonne ? "type " + o.e.type.join(" ") + " non pris" : "attendu en " + eosAdr(o.e.adr) + ", lu " + eosAdr(o.x ? o.x.adr : 0)}`, true)
      + eosListe("Réponses de la console", EOSB.erreurs, o => o.reponse, true));
    if(EOSL){
      const df = eosDiff(plan, EOSL.patch), n = eosLignes(df, EOSL.patch).length;
      d.insertAdjacentHTML("beforeend", `<p class="aide">Eos ${esc(EOSL.version)} · ${pl(EOSL.patch.length, "entrée")} au patch · ${
        df.bons.length} déjà en place, ${df.neufs.length} à ajouter, ${df.change.length} à modifier, ${pl(df.noms.length, "label")} à poser.</p>`
        + eosListe("À modifier", df.change, o => `${eosNomC(o.e)} : ${eosAdr(o.x.adr)} → ${eosAdr(o.e.adr)}${o.bonType ? "" : " · " + o.e.type.join(" ")}`)
        + eosListe("Laissés de côté, adresse prise sur l'Eos", df.bloques, o => `${eosNomC(o.e)} en ${eosAdr(o.e.adr)} : occupée par ${o.par.map(eosQui).join(", ")}`, true));
      if(n) d.append(bouton("Écrire dans l'Eos", false, () => eosEcrire()));
      if(df.bloques.length) d.append(bouton(`Écraser ${pl(df.bloques.length, "adresse prise", "adresses prises")}`, true, () => eosEcrire(true)));
      if(!n && !EOSB && !df.bloques.length && plan.l.length) d.insertAdjacentHTML("beforeend", `<p class="aide"><b>La console est déjà à jour.</b></p>`);
    }
  }
  d.append(aideRepliee("Sur l'Eos : Setup > System > Show Control > OSC, activer OSC RX et OSC TX, TCP en OSC 1.0 ; et dans "
    + "les réglages réseau, « UDP Strings & OSC » sur la carte utilisée. Lire ne change rien. Écrire passe par un utilisateur "
    + "à part : l'écran de la console ne bouge pas. Une adresse déjà prise sur l'Eos n'est jamais remplacée sans passer par « Écraser », qui dépatche le circuit qui l'occupait."));

  d.insertAdjacentHTML("beforeend", "<h5>Réveiller la console</h5>");
  d.append(champ("eos-mac", "Adresse MAC", "mac", "00:C0:16:12:34:56"), bouton("Réveiller", true, eosReveiller),
    aideRepliee("L'adresse MAC se lit sur l'Eos : Shell > Settings > Network. Le téléphone doit être sur le même réseau. "
      + "La console doit avoir été éteinte normalement et être restée sous tension : si le courant a été coupé à l'arrière, elle ne répond pas."));
  const haut = c.scrollTop;
  c.replaceChildren(d);
  c.scrollTop = haut;
}
