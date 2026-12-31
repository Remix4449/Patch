/* ---------------------------------------------------------------------------
   Patch pour Windows : remplace le pont Android (window.Regie) par des appels
   au serveur qui tourne sur le PC. Chargé avant net.js, sur le PC comme sur
   l'iPad. Les appels restent synchrones, comme dans la WebView Android.
   Le choix des fichiers, l'impression et l'enregistrement se font dans le
   navigateur ; le stockage (patchs, parc, prêts…) est gardé sur le PC et
   partagé entre tous les écrans qui l'ouvrent.
--------------------------------------------------------------------------- */
(function(){
  window.PATCH_PC = true;

  function appel(nom, args){
    const x = new XMLHttpRequest();
    x.open("POST", "/api/" + nom, false);
    x.setRequestHeader("Content-Type", "application/json");
    x.send(JSON.stringify(args));
    if(x.status !== 200) throw new Error(x.responseText || ("pont " + x.status));
    return JSON.parse(x.responseText).r;
  }

  /* ----------------------- stockage partagé ------------------------ */
  const S = Storage.prototype, poser = S.setItem, oter = S.removeItem, vider = S.clear;
  try {
    const x = new XMLHttpRequest();
    x.open("GET", "/stockage", false);
    x.send();
    const tout = JSON.parse(x.responseText);
    vider.call(localStorage);
    for(const k in tout) poser.call(localStorage, k, tout[k]);
  } catch(e){ console.warn("stockage du PC injoignable", e); }

  /* Retour sur la page : si le téléphone ou l'autre écran a changé quelque
     chose, on recharge pour l'afficher. */
  document.addEventListener("visibilitychange", () => {
    if(document.hidden) return;
    fetch("/stockage", { cache:"no-store" }).then(r => r.json()).then(tout => {
      for(const k in tout) if(localStorage.getItem(k) !== tout[k]) { location.reload(); return; }
    }).catch(() => {});
  });

  /* Page d'accueil commune : elle est servie par Q visualiser, sur le même PC
     (port 8484, ou celui que l'accueil donne dans ?accueil=). Le bouton
     « Retour » n'apparaît que si elle répond : ailleurs, rien ne change. */
  let accueil = new URLSearchParams(location.search).get("accueil");
  try {
    if(/^\d{1,5}$/.test(accueil || "")) sessionStorage.setItem("accueil", accueil);
    else accueil = sessionStorage.getItem("accueil") || "8484";
  } catch(e){ accueil = accueil || "8484"; }
  window.addEventListener("load", () => {
    const adresse = "http://" + location.hostname + ":" + accueil + "/";
    fetch(adresse + "api/accueil", { cache:"no-store" }).then(r => r.json()).then(o => {
      const barre = document.querySelector(".tabbar .in");
      if(o.accueil !== "q-visualiser" || !barre) return;
      const a = document.createElement("a");
      a.className = "tb";
      a.href = adresse;
      a.textContent = "‹ Retour";
      a.setAttribute("aria-label", "Retour à la page d'accueil commune");
      a.style.textDecoration = "none";
      barre.prepend(a);
    }).catch(() => {});
  });

  let file = Promise.resolve();
  function envoyer(o){
    const corps = JSON.stringify(o);
    file = file.then(() => fetch("/stockage", { method:"POST", body:corps,
      headers:{ "Content-Type":"application/json" } })).catch(() => {});
  }
  S.setItem = function(k, v){
    poser.call(this, k, v);
    if(this === localStorage) envoyer({ k:String(k), v:String(v) });
  };
  S.removeItem = function(k){
    oter.call(this, k);
    if(this === localStorage) envoyer({ k:String(k) });
  };
  S.clear = function(){
    vider.call(this);
    if(this === localStorage) envoyer({ tout:true });
  };

  /* ------------------------------ pont ------------------------------ */
  let noms = [];
  try {
    const x = new XMLHttpRequest();
    x.open("GET", "/api", false);
    x.send();
    noms = JSON.parse(x.responseText);
  } catch(e){ console.warn("Patch pour Windows injoignable", e); return; }

  const R = {};
  noms.forEach(n => { R[n] = function(){ return appel(n, Array.prototype.slice.call(arguments)); }; });

  function choisir(accept, cb, annule){
    const i = document.createElement("input");
    i.type = "file";
    i.accept = accept;
    i.style.display = "none";
    document.body.append(i);
    i.onchange = () => { const f = i.files && i.files[0]; i.remove(); f ? cb(f) : annule(); };
    i.addEventListener("cancel", () => { i.remove(); annule(); });
    i.click();
  }

  /* GDTF et MVR : le fichier part au PC, qui le lit avec le code Android. */
  function importer(mvr){
    choisir(mvr ? ".mvr,.xml" : ".gdtf,.zip", f => {
      fetch("/televerser?t=" + (mvr ? "mvr" : "gdtf"), { method:"POST", body:f });
    }, () => fetch("/televerser?t=annule", { method:"POST" }));
    appel(mvr ? "mvrStart" : "gdtfStart", []);
  }
  R.gdtfStart = () => importer(false);
  R.mvrStart = () => importer(true);

  /* Fichiers texte : tout se passe dans le navigateur. */
  let etatFichier = "{}";
  R.fichierEtat = () => etatFichier;
  R.fichierOuvrir = () => {
    etatFichier = "{}";
    choisir(".json,.csv,.ics,.txt,application/json,text/csv,text/calendar,text/plain", f => {
      const r = new FileReader();
      r.onload = () => { etatFichier = JSON.stringify({ pret:true, texte:String(r.result || "") }); };
      r.onerror = () => { etatFichier = JSON.stringify({ erreur:"lecture impossible" }); };
      r.readAsText(f);
    }, () => { etatFichier = JSON.stringify({ erreur:"annulé" }); });
  };
  R.fichierEnregistrer = (nom, mime, texte) => {
    const a = document.createElement("a");
    a.href = URL.createObjectURL(new Blob([texte], { type:(mime || "text/plain") + ";charset=utf-8" }));
    a.download = nom;
    document.body.append(a); a.click(); a.remove();
    setTimeout(() => URL.revokeObjectURL(a.href), 4000);
    etatFichier = JSON.stringify({ pret:true });
  };

  /* Impression : la boîte du navigateur, qui sait enregistrer en PDF. */
  R.imprimer = (html, nom) => {
    const f = document.createElement("iframe");
    f.style.cssText = "position:fixed;right:0;bottom:0;width:0;height:0;border:0";
    document.body.append(f);
    const d = f.contentWindow.document;
    d.open(); d.write(html); d.close();
    const avant = document.title;
    document.title = nom || "patch";
    setTimeout(() => {
      try { f.contentWindow.focus(); f.contentWindow.print(); } catch(e){}
      document.title = avant;
      setTimeout(() => f.remove(), 60000);
    }, 400);
    return true;
  };

  window.Regie = R;
})();
