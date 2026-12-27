// What the operations team would watch, read from the server every few seconds while it is on screen.
import { $, answeredBy, api, printBill, sleep } from './common.js';

let token;

async function refresh() {
  if (!token) {
    const login = await api('POST', '/api/auth/login', { body: { email: 'admin@demo.tomato', password: 'tomato-demo-2026' } });
    token = login.data?.token;
  }
  const { status, data } = await api('GET', '/api/ops/now', { token });
  if (status !== 200) return;
  printBill('#now', [
    ['Riders online', data.riders_online],
    ['Orders waiting for a rider', data.orders_waiting],
    ['Ready to first offer, last hour, 95% within', data.offer_p95_seconds === null ? 'no orders yet' : `${data.offer_p95_seconds} s`],
    ['The queue is behind by', `${data.queue_behind_seconds} s`],
    ...Object.entries(answeredBy).sort().map(([server, count]) => [`Answers to this page from ${server}`, count])
  ]);
}

// The lines are there from the start, so that nothing jumps when the first numbers arrive.
printBill('#now', ['Riders online', 'Orders waiting for a rider', 'Ready to first offer, last hour, 95% within', 'The queue is behind by',
  'Answers to this page from server-1', 'Answers to this page from server-2'].map(name => [name, '…']));

let onScreen = false;
new IntersectionObserver(entries => { onScreen = entries.at(-1).isIntersecting; }).observe($('.proof'));

(async () => {
  for (;;) {
    if (onScreen && !document.hidden) await refresh().catch(() => { /* the next look will tell */ });
    await sleep(onScreen ? 4000 : 500);
  }
})();
