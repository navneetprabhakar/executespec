import {renderToStaticMarkup} from 'react-dom/server';
import {expect, it} from 'vitest';
import {fileIcon, fileIconFor} from './IdeIcons';

it.each(['constructor', '__proto__', 'x.constructor', 'x.__proto__', 'toString'])(
  'falls back safely for the filename %s',
  (name) => {
    expect(fileIconFor(name)).toBe(fileIconFor('unknown.synthetic-extension'));
    expect(renderToStaticMarkup(fileIcon(name))).toContain('<svg');
  },
);
it('preserves recognized filenames and extension mappings', () => {
  expect(fileIconFor('src/index.ts')).toBe(fileIconFor('main.ts'));
  expect(fileIconFor('Dockerfile')).not.toBe(fileIconFor('unknown.synthetic-extension'));
});
