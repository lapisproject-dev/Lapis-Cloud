/*
 * V1.9.379 -- service worker of the push notifications. It has exactly two jobs: show a fixed notification and open the messages page.
 * The push payload is deliberately ignored (the server sends none). No fetch handler, no cache.
 */
'use strict';

self.addEventListener('push', (event) => {
  const title = (new URL(self.location.href).searchParams.get('t') || '').slice(0, 80) || 'Neue Nachricht';
  event.waitUntil(
    self.registration.showNotification(title, {
      tag: 'lapis-new-message',
      renotify: false,
      data: {},
    }),
  );
});

self.addEventListener('notificationclick', (event) => {
  event.notification.close();
  event.waitUntil(
    self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then((windows) => {
      for (const client of windows) {
        if (new URL(client.url).pathname === '/app') {
          client.postMessage({ type: 'lapis-open-messages' });
          return client.focus();
        }
      }
      return self.clients.openWindow('/app#/messages');
    }),
  );
});
