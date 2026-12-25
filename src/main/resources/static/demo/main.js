import { $, narrow } from './common.js';
import { oneOrder } from './one-order.js';
import { rush } from './rush.js';

function button(id, demo) {
  $(id).addEventListener('click', async () => {
    const buttons = [$('#rush'), $('#one')];
    buttons.forEach(b => { b.disabled = true; });
    for (const part of ['#follow', '#bill', '#problem']) $(part).hidden = true;
    for (const part of ['#steps', '#tickets', '#answer']) $(part).replaceChildren();
    if (narrow()) $('.rail').scrollIntoView({ behavior: 'smooth' });
    try {
      await demo();
    } catch (error) {
      $('#problem').textContent = error.message.startsWith('429')
          ? 'Too many runs in one minute from your network. Wait a minute, then start again.'
          : `The run stopped: ${error.message}. Start it again.`;
      $('#problem').hidden = false;
    } finally {
      buttons.forEach(b => { b.disabled = false; });
    }
  });
}

button('#rush', rush);
button('#one', () => oneOrder($('#ignore').checked));
