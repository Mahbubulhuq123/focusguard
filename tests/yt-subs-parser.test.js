'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {
  extractAssignedJson,
  extractInnertubeConfig,
  collectChannelsAndContinuation
} = require('../extension/yt-subs-parser');

test('extractAssignedJson parses balanced JSON with nested braces and escaped quotes', () => {
  const html = `<script>var ytInitialData = {"title":"A \\"quoted\\" {brace}","items":[1,2]};</script>`;
  const parsed = extractAssignedJson(html, 'var ytInitialData = ');
  assert.deepEqual(parsed, { title: 'A "quoted" {brace}', items: [1, 2] });
});

test('extractInnertubeConfig extracts apiKey, clientVersion, sessionIndex, visitorData, and loggedIn status', () => {
  const html = `ytcfg.set({"INNERTUBE_API_KEY":"AIzaTest123","INNERTUBE_CLIENT_VERSION":"2.20261210.01.00","LOGGED_IN":true,"SESSION_INDEX":"1","VISITOR_DATA":"CgtTest","DELEGATED_SESSION_ID":"12345"});`;
  assert.deepEqual(extractInnertubeConfig(html), {
    apiKey: 'AIzaTest123',
    clientVersion: '2.20261210.01.00',
    loggedIn: true,
    sessionIndex: '1',
    visitorData: 'CgtTest',
    delegatedSessionId: '12345'
  });
  assert.equal(extractInnertubeConfig(`{"LOGGED_IN":false}`).loggedIn, false);
});

test('collectChannelsAndContinuation prefers channel-list continuation over unrelated tokens', () => {
  const sample = {
    sidebar: {
      continuationItemRenderer: {
        continuationEndpoint: { continuationCommand: { token: 'UNRELATED_SIDEBAR_TOKEN' } }
      }
    },
    gridRenderer: {
      items: [
        {
          channelRenderer: {
            channelId: 'UCYO_jab_esuFRV4b17AJtAw',
            title: { simpleText: '3Blue1Brown' },
            navigationEndpoint: { browseEndpoint: { canonicalBaseUrl: '/@3blue1brown' } },
            descriptionSnippet: { runs: [{ text: 'Animated math ' }, { text: 'lessons.' }] }
          }
        },
        {
          channelRenderer: {
            channelId: 'UCYO_jab_esuFRV4b17AJtAw',
            title: { simpleText: '3Blue1Brown Duplicate' }
          }
        },
        {
          continuationItemRenderer: {
            continuationEndpoint: {
              continuationCommand: { token: 'NEXT_PAGE_TOKEN_XYZ' }
            }
          }
        }
      ]
    }
  };

  const result = collectChannelsAndContinuation(sample);
  assert.equal(result.channels.length, 1);
  assert.deepEqual(result.channels[0], {
    id: 'UCYO_jab_esuFRV4b17AJtAw',
    handle: '@3blue1brown',
    name: '3Blue1Brown',
    description: 'Animated math lessons.'
  });
  assert.equal(result.continuation, 'NEXT_PAGE_TOKEN_XYZ');
});
