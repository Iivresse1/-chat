const blocksUrl = '/api/messenger/blocks';

export function readBlocks(scope, read) {
  return read(scope, blocksUrl);
}

export function addBlockAction(item, userId, name, addAction, mutate) {
  addAction(item, '拉黑', name, button => {
    if (window.confirm('拉黑 ' + name + '？这会解除好友关系并撤销待处理申请，聊天记录仍可查看。')) {
      mutate(button, blocksUrl + '/' + encodeURIComponent(userId), '已拉黑。', 'PUT');
    }
  });
}

export function addDeleteFriendAction(item, userId, name, addAction, mutate) {
  addAction(item, '删除好友', name, button => {
    if (window.confirm('删除好友 ' + name + '？聊天记录仍可查看。')) {
      mutate(button, '/api/messenger/friends/' + encodeURIComponent(userId), '已删除好友。', 'DELETE');
    }
  });
}

export function renderBlocks(list, blocked, row, fill, addAction, mutate) {
  fill(list, blocked.map(user => {
    const item = row(user.username);
    addAction(item, '解除拉黑', user.username, button =>
      mutate(button, blocksUrl + '/' + encodeURIComponent(user.user_id), '已解除拉黑。', 'DELETE'));
    return item;
  }), '黑名单为空');
}
