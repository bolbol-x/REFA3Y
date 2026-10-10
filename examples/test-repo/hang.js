cloudstream.registerExtension({ name: 'Hangs forever', internalName: 'hang', language: 'en', types: ['Movie'], tvTypes: ['Movie'],
  getMainPage() { while (true) {} }, search() { return new Promise(() => {}); } });
