cloudstream.registerExtension({ name: 'Broken (throws)', internalName: 'broken', language: 'en', types: ['Movie'], tvTypes: ['Movie'],
  getMainPage() { throw new Error('this extension always fails'); }, search() { return undefined.x; } });
