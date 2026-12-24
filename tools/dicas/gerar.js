// Gera as ilustrações das dicas do carregamento. Uso: node tools/dicas/gerar.js <pasta de saída dos PNG>
const { chromium } = require('playwright'); const path = require('path');
(async () => {
  const out = process.argv[2] || '.'; const b = await chromium.launch(); const p = await b.newPage({ viewport: { width: 960, height: 2700 } });
  p.on('pageerror', e => console.log('ERRO', e.message));
  await p.goto('file://' + path.join(__dirname, 'dicas.html'));
  const names = ['genres', 'unify', 'games', 'sources', 'feedback']; const c = await p.locator('.c').all();
  for (let i = 0; i < c.length; i++) await c[i].screenshot({ path: path.join(out, 'load_' + names[i] + '.png') });
  await b.close();
})();
