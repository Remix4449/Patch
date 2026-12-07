/* Page web privée de Patch : parc et prêts, envoyés par l'app du téléphone.
   Ce Worker n'est servi que sur le domaine protégé par Cloudflare Access
   (workers_dev et preview désactivés) ; il refuse en plus toute requête
   arrivée sans le jeton qu'Access ajoute. Aucune donnée dans ce dépôt public :
   tout est dans le KV « DONNEES ». */

const MAX = 2 * 1024 * 1024;

export default {
  async fetch(req, env) {
    if (!req.headers.get("cf-access-jwt-assertion"))
      return new Response("Accès réservé.", { status: 403 });
    const url = new URL(req.url);
    const json = (o, st) => new Response(JSON.stringify(o), { status: st || 200,
      headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" } });
    const lire = async k => { try { return JSON.parse(await env.DONNEES.get(k) || "null"); } catch (e) { return null; } };

    /* Le téléphone envoie tout ; la réponse lui rend les prêts faits sur la
       page qu'il n'a pas encore pris. Ceux qu'il renvoie à jour sont oubliés. */
    if (url.pathname === "/api/envoi" && req.method === "POST") {
      const t = await req.text();
      if (t.length > MAX) return new Response("Trop gros", { status: 413 });
      let o;
      try { o = JSON.parse(t); } catch (e) { return new Response("JSON invalide", { status: 400 }); }
      if (!o || o.format !== "patch-web") return new Response("Format inconnu", { status: 400 });
      o.recu = new Date().toISOString();
      await env.DONNEES.put("dernier", JSON.stringify(o));
      const pris = new Map((o.prets || []).map(x => [x.id, x.maj || 0]));
      const modifs = ((await lire("modifs")) || []).filter(m => !(pris.get(m.id) >= m.maj));
      await env.DONNEES.put("modifs", JSON.stringify(modifs));
      return json({ ok: true, modifs });
    }

    /* Un prêt ajouté, modifié ou rendu depuis la page. */
    if (url.pathname === "/api/pret" && req.method === "POST") {
      let p;
      try { p = JSON.parse(await req.text()); } catch (e) { return json({ erreur: "JSON invalide" }, 400); }
      const modifs = (await lire("modifs")) || [];
      const base = ((await lire("dernier")) || {}).prets || [];
      const avant = (p.id && (modifs.find(m => m.id === p.id) || base.find(x => x.id === p.id))) || {};
      const o = { ...avant, type: "pret", maj: Date.now() };
      o.id = avant.id || "w" + Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
      ["titre", "sens", "tiers", "debut", "fin", "spectacle", "note"].forEach(k => {
        if (typeof p[k] === "string") { if (p[k].trim()) o[k] = p[k].trim().slice(0, 300); else delete o[k]; }
      });
      if (typeof p.fait === "boolean") { if (p.fait) o.fait = true; else delete o.fait; }
      if (!o.titre || !o.tiers) return json({ erreur: "Matériel et Qui sont obligatoires" }, 400);
      if (o.debut && o.fin && o.fin < o.debut) return json({ erreur: "Retour avant la sortie" }, 400);
      await env.DONNEES.put("modifs", JSON.stringify(modifs.filter(m => m.id !== o.id).concat(o)));
      return json({ ok: true, pret: o });
    }

    if (url.pathname === "/api/donnees") {
      const d = (await lire("dernier")) || {};
      d.modifs = (await lire("modifs")) || [];
      return json(d);
    }
    if (url.pathname === "/")
      return new Response(PAGE, { headers: { "content-type": "text/html; charset=utf-8",
        "cache-control": "no-store", "x-robots-tag": "noindex" } });
    return new Response("Introuvable", { status: 404 });
  }
};

const PAGE = `<!DOCTYPE html>
<html lang="fr"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="robots" content="noindex">
<title>Parc et prêts</title>
<style>
:root{--f:#fff;--t:#1a1a1a;--m:#6b6b6b;--b:#e3e3e3;--c:#f6f6f4;--a:#c2410c;--r:#b91c1c;--v:#15803d}
@media(prefers-color-scheme:dark){:root{--f:#141414;--t:#eee;--m:#9a9a9a;--b:#2c2c2c;--c:#1d1d1d;--a:#fb923c;--r:#f87171;--v:#4ade80}}
*{box-sizing:border-box}body{margin:0;font:15px/1.4 system-ui,sans-serif;background:var(--f);color:var(--t)}
header{display:flex;align-items:center;gap:12px;padding:14px 20px;border-bottom:1px solid var(--b);flex-wrap:wrap}
h1{font-size:18px;margin:0;flex:1}small,.m{color:var(--m)}
nav button,.nv button{font:inherit;padding:8px 14px;border:1px solid var(--b);background:var(--c);color:var(--t);border-radius:8px;cursor:pointer}
nav button.on{background:var(--a);border-color:var(--a);color:#fff}
main{max-width:1100px;margin:0 auto;padding:16px 20px 40px}
.nv{display:flex;align-items:center;gap:10px;margin-bottom:10px}.nv b{flex:1;font-size:17px;text-transform:capitalize}
.g{display:grid;grid-template-columns:repeat(7,1fr);border-top:1px solid var(--b);border-left:1px solid var(--b)}
.g div{border-right:1px solid var(--b);border-bottom:1px solid var(--b);min-height:84px;padding:3px;font-size:12px;overflow:hidden}
.g .e{min-height:0;background:var(--c);text-align:center;color:var(--m);padding:5px}
.g .h{opacity:.4}.g .j{color:var(--m)}.g .auj .j{color:var(--a);font-weight:700}
.p{display:block;margin-top:2px;padding:1px 5px;border-radius:4px;background:var(--a);color:#fff;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.p.em{background:#2563eb}.p.fait{opacity:.45}
h2{font-size:15px;margin:22px 0 6px}
table{width:100%;border-collapse:collapse}td,th{text-align:left;padding:7px 8px;border-bottom:1px solid var(--b);vertical-align:top}
th{font-weight:600;color:var(--m);font-size:13px}.r{color:var(--r)}.v{color:var(--v)}
.bt{font:inherit;font-size:13px;padding:4px 10px;border:1px solid var(--b);background:var(--c);color:var(--t);border-radius:6px;cursor:pointer}
.bt.pr{background:var(--a);border-color:var(--a);color:#fff}.att{font-size:12px;color:var(--a)}
form.f{display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:10px;padding:14px;margin:0 0 16px;border:1px solid var(--b);border-radius:10px;background:var(--c)}
form.f label{display:flex;flex-direction:column;gap:3px;font-size:13px;color:var(--m)}
form.f input,form.f select{font:inherit;padding:8px;border:1px solid var(--b);border-radius:6px;background:var(--f);color:var(--t)}
form.f .ac{grid-column:1/-1;display:flex;gap:8px;align-items:center}
input[type=search]{font:inherit;padding:9px 12px;width:100%;max-width:380px;border:1px solid var(--b);border-radius:8px;background:var(--c);color:var(--t)}
</style></head><body>
<header><h1>Parc et prêts <small id="s"></small></h1>
<nav><button data-v="prets" class="on">Prêts</button> <button data-v="parc">Parc</button></nav></header>
<main id="z"><p class="m">Chargement…</p></main>
<script>
let D = {}, V = "prets", M = new Date(), Q = "", F = null, ERR = "";
M.setDate(1);
const esc = s => String(s == null ? "" : s).replace(/[&<>"]/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;"}[c]));
const iso = d => d.getFullYear() + "-" + String(d.getMonth()+1).padStart(2,"0") + "-" + String(d.getDate()).padStart(2,"0");
const jr = s => s ? new Date(s + "T12:00").toLocaleDateString("fr-FR", { day:"numeric", month:"short" }) : "—";
const emprunt = x => /^emprunt/i.test(x.sens || "");
const qui = x => (emprunt(x) ? "Emprunté à " : "Prêté à ") + (x.tiers || "?");
const z = document.getElementById("z");

/* Les prêts du téléphone, plus ceux faits ici qu'il n'a pas encore repris. */
function tousPrets(){
  const m = new Map((D.prets || []).map(x => [x.id, x]));
  (D.modifs || []).forEach(x => { const a = m.get(x.id); if(!a || (a.maj || 0) < x.maj) m.set(x.id, Object.assign({}, x, { attente:true })); });
  return [...m.values()];
}
function formulaire(){
  const x = F.x || {}, v = k => esc(x[k] || "");
  return '<form class="f" id="fp"><label>Matériel *<input name="titre" required value="' + v("titre") + '" placeholder="2x 613sx, 4x F1"></label>'
    + '<label>Sens<select name="sens"><option>Prêté à</option><option' + (emprunt(x) ? " selected" : "") + '>Emprunté à</option></select></label>'
    + '<label>Qui *<input name="tiers" required value="' + v("tiers") + '" placeholder="Théâtre, compagnie"></label>'
    + '<label>Sortie<input type="date" name="debut" value="' + v("debut") + '"></label>'
    + '<label>Retour<input type="date" name="fin" value="' + v("fin") + '"></label>'
    + '<label>Spectacle<input name="spectacle" value="' + v("spectacle") + '"></label>'
    + '<div class="ac"><button class="bt pr">' + (x.id ? "Enregistrer" : "Ajouter le prêt") + '</button><button type="button" class="bt" id="fa">Annuler</button>'
    + (ERR ? '<span class="r">' + esc(ERR) + '</span>' : "") + '</div></form>';
}
function envoyer(o){
  ERR = "";
  return fetch("/api/pret", { method:"POST", headers:{ "content-type":"application/json" }, body:JSON.stringify(o) })
    .then(r => r.json()).then(r => {
      if(r.erreur){ ERR = r.erreur; rendre(); return; }
      D.modifs = (D.modifs || []).filter(m => m.id !== r.pret.id).concat(r.pret);
      F = null; rendre();
    }).catch(() => { ERR = "Envoi impossible"; rendre(); });
}
function prets(){
  const P = tousPrets(), auj = iso(new Date());
  const an = M.getFullYear(), mo = M.getMonth();
  const d0 = new Date(an, mo, 1), dec = (d0.getDay() + 6) % 7, debut = new Date(an, mo, 1 - dec);
  const fin = new Date(an, mo + 1, 0), n = Math.ceil((dec + fin.getDate()) / 7) * 7;
  let h = F ? formulaire() : '<p><button class="bt pr" id="np">+ Nouveau prêt</button></p>';
  h += '<div class="nv"><button id="pr">◀</button><b>' + d0.toLocaleDateString("fr-FR", { month:"long", year:"numeric" })
    + '</b><button id="ac">Aujourd\\'hui</button><button id="sv">▶</button></div><div class="g">'
    + ["lun","mar","mer","jeu","ven","sam","dim"].map(j => '<div class="e">' + j + '</div>').join("");
  for(let i = 0; i < n; i++){
    const d = new Date(debut); d.setDate(debut.getDate() + i);
    const j = iso(d), dans = P.filter(x => x.debut && x.debut <= j && (x.fin || x.debut) >= j);
    h += '<div class="' + (d.getMonth() !== mo ? "h" : "") + (j === auj ? " auj" : "") + '"><span class="j">' + d.getDate() + '</span>'
      + dans.map(x => '<span class="p' + (emprunt(x) ? " em" : "") + (x.fait ? " fait" : "") + '" title="' + esc(x.titre + " · " + qui(x))
      + '">' + esc(x.titre) + '</span>').join("") + '</div>';
  }
  h += '</div>';
  const grp = [["En retard", x => !x.fait && x.fin && x.fin < auj],
    ["En cours", x => !x.fait && x.debut && x.debut <= auj && !(x.fin && x.fin < auj)],
    ["À venir", x => !x.fait && (!x.debut || x.debut > auj)],
    ["Rendus", x => x.fait]];
  grp.forEach(([t, f]) => {
    let l = P.filter(f).sort((a, b) => (a.debut || "9").localeCompare(b.debut || "9"));
    if(t === "Rendus") l = l.reverse().slice(0, 20);
    if(!l.length) return;
    h += '<h2>' + t + ' (' + l.length + ')</h2><table><tr><th>Matériel</th><th>Qui</th><th>Sortie</th><th>Retour</th><th>Spectacle / note</th><th></th></tr>'
      + l.map(x => '<tr><td>' + esc(x.titre) + '</td><td>' + esc(qui(x)) + '</td><td>' + jr(x.debut) + '</td><td class="'
      + (t === "En retard" ? "r" : t === "Rendus" ? "v" : "") + '">' + jr(x.fin) + '</td><td class="m">'
      + esc([x.spectacle, x.lieu, x.note].filter(Boolean).join(" · "))
      + (x.attente ? ' <span class="att">en attente du téléphone</span>' : "") + '</td><td style="white-space:nowrap">'
      + (x.fait ? '<button class="bt" data-a="remettre" data-id="' + esc(x.id) + '">Pas rendu</button>'
                : '<button class="bt pr" data-a="rendu" data-id="' + esc(x.id) + '">Rendu</button>')
      + ' <button class="bt" data-a="modif" data-id="' + esc(x.id) + '">Modifier</button></td></tr>').join("") + '</table>';
  });
  if(!P.length) h += '<p class="m">Aucun prêt reçu du téléphone.</p>';
  z.innerHTML = h;
  document.getElementById("pr").onclick = () => { M.setMonth(M.getMonth() - 1); rendre(); };
  document.getElementById("sv").onclick = () => { M.setMonth(M.getMonth() + 1); rendre(); };
  document.getElementById("ac").onclick = () => { M = new Date(); M.setDate(1); rendre(); };
  const np = document.getElementById("np");
  if(np) np.onclick = () => { F = { x:{} }; ERR = ""; rendre(); };
  const fp = document.getElementById("fp");
  if(fp){
    document.getElementById("fa").onclick = () => { F = null; ERR = ""; rendre(); };
    fp.onsubmit = e => {
      e.preventDefault();
      const o = Object.fromEntries(new FormData(fp));
      if(F.x.id) o.id = F.x.id;
      envoyer(o);
    };
  }
  z.querySelectorAll("button[data-a]").forEach(b => b.onclick = () => {
    const x = P.find(y => y.id === b.dataset.id);
    if(!x) return;
    if(b.dataset.a === "modif"){ F = { x }; ERR = ""; rendre(); window.scrollTo(0, 0); return; }
    envoyer({ id:x.id, fait:b.dataset.a === "rendu", fin:b.dataset.a === "rendu" && !x.fin ? iso(new Date()) : undefined });
  });
}

const COL = {
  proj:["Projecteurs", [["nom","Nom"],["marque","Marque"],["fam","Famille"],["w","Puissance"],["kg","Poids"],["nb","Nb"]]],
  mach:["Machinerie", [["nom","Nom"],["type","Type"],["nb","Nb"],["l","Long."],["h","Haut."],["charge","Charge"]]],
  haut:["Hauteurs", [["nom","Nom"],["type","Type"],["pos","Position"],["h","Hauteur (m)"],["charge","Charge (kg)"],["note","Note"]]],
  div:["Autre matériel", [["nom","Nom"],["type","Type"],["marque","Marque"],["nb","Nb"]]]
};
function parc(){
  const p = D.parc || {};
  let h = '<input type="search" id="q" placeholder="Chercher dans le parc" value="' + esc(Q) + '">';
  const q = Q.toLowerCase();
  Object.keys(COL).forEach(k => {
    const [t, cs] = COL[k];
    const l = (p[k] || []).filter(x => !q || JSON.stringify(x).toLowerCase().includes(q));
    if(!l.length) return;
    h += '<h2>' + t + ' (' + l.length + ')</h2><table><tr>' + cs.map(c => '<th>' + c[1] + '</th>').join("") + '</tr>'
      + l.map(x => '<tr>' + cs.map(c => '<td>' + esc(x[c[0]]) + (c[0] === "nom" && x.ici ? " 🏠" : "") + '</td>').join("") + '</tr>').join("") + '</table>';
  });
  z.innerHTML = h;
  const i = document.getElementById("q");
  i.oninput = () => { Q = i.value; const p0 = i.selectionStart; parc(); const j = document.getElementById("q"); j.focus(); j.setSelectionRange(p0, p0); };
}
function rendre(){ V === "prets" ? prets() : parc(); }
document.querySelectorAll("nav button").forEach(b => b.onclick = () => {
  V = b.dataset.v; document.querySelectorAll("nav button").forEach(x => x.classList.toggle("on", x === b)); rendre();
});
fetch("/api/donnees", { cache:"no-store" }).then(r => r.json()).then(o => {
  D = o || {};
  document.getElementById("s").textContent = D.envoye
    ? (D.salle ? D.salle + " · " : "") + "envoyé du téléphone le " + new Date(D.envoye).toLocaleString("fr-FR", { dateStyle:"short", timeStyle:"short" }) : "rien reçu pour l'instant";
  rendre();
}).catch(() => { z.innerHTML = '<p class="r">Lecture impossible.</p>'; });
</script></body></html>`;
