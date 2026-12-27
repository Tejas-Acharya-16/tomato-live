// The four rails: one small ticket for each order that went to two riders.
import { $ } from './common.js';

for (const rail of document.querySelectorAll('.spike[data-tickets]')) {
  for (let n = 0; n < Number(rail.dataset.tickets); n++) {
    const paper = document.createElement('i');
    paper.style.setProperty('--n', n);
    rail.append(paper);
  }
}
// They are hung up one after another when the visitor gets there.
new IntersectionObserver((entries, observer) => {
  if (!entries.at(-1).isIntersecting) return;
  $('#layers').classList.add('fall');
  observer.disconnect();
}).observe($('#layers'));
