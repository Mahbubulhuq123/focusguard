'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { classifyYoutubeUrl, evaluateVideoAccess, isCardWhitelisted } = require('../extension/yt-rules');

test('classifyYoutubeUrl distinguishes home, study-feed, shorts, feed, search, watch, and channel', () => {
  assert.equal(classifyYoutubeUrl('https://www.youtube.com/'), 'home');
  assert.equal(classifyYoutubeUrl('https://www.youtube.com/feed/subscriptions'), 'study-feed');
  assert.equal(classifyYoutubeUrl('https://www.youtube.com/feed/playlists'), 'study-feed');
  assert.equal(classifyYoutubeUrl('https://www.youtube.com/shorts/abc12345678'), 'shorts');
  assert.equal(classifyYoutubeUrl('https://www.youtube.com/gaming'), 'feed');
  assert.equal(classifyYoutubeUrl('https://www.youtube.com/feed/explore'), 'feed');
  assert.equal(classifyYoutubeUrl('https://www.youtube.com/results?search_query=linear+algebra'), 'search');
  assert.equal(classifyYoutubeUrl('https://www.youtube.com/watch?v=fNk_zzaMoSs'), 'watch');
  assert.equal(classifyYoutubeUrl('https://youtu.be/fNk_zzaMoSs'), 'watch');
  assert.equal(classifyYoutubeUrl('https://www.youtube.com/embed/fNk_zzaMoSs'), 'watch');
  assert.equal(classifyYoutubeUrl('https://www.youtube.com/@3blue1brown/videos'), 'channel');
});

test('isCardWhitelisted matches canonical channelId, @handle, or exact channelName', () => {
  const policy = {
    whitelistedChannels: [
      { id: 'UCYO_jab_esuFRV4b17AJtAw', handle: '@3blue1brown', name: '3Blue1Brown' }
    ]
  };
  assert.equal(isCardWhitelisted({ channelId: 'UCYO_jab_esuFRV4b17AJtAw' }, policy), true);
  assert.equal(isCardWhitelisted({ channelHandle: '@3Blue1Brown' }, policy), true);
  assert.equal(isCardWhitelisted({ channelName: '3blue1brown' }, policy), true);
  assert.equal(isCardWhitelisted({ channelName: 'Random Gaming' }, policy), false);
});

test('evaluateVideoAccess allows whitelisted channels and Education category, denies others and explicit blocklist', () => {
  const policy = {
    allowEducationCategory: true,
    whitelistedChannels: [
      { id: 'UCYO_jab_esuFRV4b17AJtAw', handle: '@3blue1brown', name: '3Blue1Brown' }
    ],
    blockedChannels: [
      { id: 'UCBlockedChannel12345678', handle: '@fakeedu', name: 'Fake Edu' }
    ]
  };

  // Whitelisted channel allowed even without Education category
  const byId = evaluateVideoAccess(
    { channelId: 'UCYO_jab_esuFRV4b17AJtAw', category: 'Science & Technology' },
    policy
  );
  assert.equal(byId.allowed, true);

  // Whitelisted handle allowed case-insensitively
  const byHandle = evaluateVideoAccess(
    { channelHandle: '@3Blue1Brown', category: 'People & Blogs' },
    policy
  );
  assert.equal(byHandle.allowed, true);

  // Non-whitelisted channel allowed if YouTube category is Education
  const byEdu = evaluateVideoAccess(
    { channelId: 'UCOtherEduChannel1234567', category: 'Education' },
    policy
  );
  assert.equal(byEdu.allowed, true);

  // Explicit blocklist overrides Education category
  const blockedOverride = evaluateVideoAccess(
    { channelId: 'UCBlockedChannel12345678', category: 'Education' },
    policy
  );
  assert.equal(blockedOverride.allowed, false);

  // Entertainment channel denied
  const entertainment = evaluateVideoAccess(
    { channelId: 'UCGamingChannel123456789', category: 'Gaming' },
    policy
  );
  assert.equal(entertainment.allowed, false);

  // Education category denied when toggle is off
  const strictOnly = evaluateVideoAccess(
    { channelId: 'UCOtherEduChannel1234567', category: 'Education' },
    { ...policy, allowEducationCategory: false }
  );
  assert.equal(strictOnly.allowed, false);
});
