import { $ } from './common.js';
import './attacks.js';
import './ops.js';
import './proof.js';
import { clearLine } from './line.js';
import { oneOrder } from './one-order.js';
import { emptyBill, rush } from './rush.js';

let latest = 0;

/** The visitor may switch at any time: the demo that is no longer wanted stops by itself. */
async function start(demo) {
  const mine = ++latest;
  const wanted = () => mine === latest;
  for (const part of ['#follow', '#problem']) $(part).hidden = true;
  for (const part of ['#steps', '#tickets', '#answer', '#bill']) $(part).replaceChildren();
  $('#rush').textContent = demo === rush ? 'The dinner rush is on' : 'Start the dinner rush';
  $('#rush').disabled = demo === rush;
  clearLine();
  if (demo === rush) emptyBill();
  try {
    await demo(wanted);
  } catch (error) {
    if (!wanted()) return;
    $('#problem').textContent = error.message.startsWith('429')
        ? 'Too many runs in one minute from your network. Wait a minute, then start again.'
        : `The run stopped: ${error.message}. Start it again.`;
    $('#problem').hidden = false;
  }
  if (wanted()) {
    $('#rush').textContent = 'Run the dinner rush again';
    $('#rush').disabled = false;
  }
}

$('#rush').addEventListener('click', () => start(rush));
$('#one').addEventListener('click', () => start(oneOrder));

const command = `curl -X POST ${location.origin}/api/auth/login \\
  -H 'Content-Type: application/json' \\
  -d '{"email":"customer@demo.tomato","password":"tomato-demo-2026"}'`;
$('#curl').textContent = command;
$('#copy').addEventListener('click', async () => {
  await navigator.clipboard.writeText(command);
  $('#copy').textContent = 'Copied';
  setTimeout(() => { $('#copy').textContent = 'Copy the command'; }, 2000);
});

// The rush starts by itself, once somebody is looking. Not for people who asked for less movement.
emptyBill();
if (matchMedia('(prefers-reduced-motion: reduce)').matches) {
  $('#railHint').textContent = 'Order tickets hang here while they are open';
} else if (document.hidden) {
  document.addEventListener('visibilitychange', () => { if (latest === 0) start(rush); }, { once: true });
} else {
  start(rush);
}
