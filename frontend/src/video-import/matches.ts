type SceneOrder = { sceneId: string; seq: number };

/** 이미 연결됐거나 확인하지 못한 자리는 제안하지 않는다. 호출자가 읽을 수 있는 장면만 넘긴다. */
export function suggestSceneMatches<FileItem, Scene extends SceneOrder>(
  files: readonly FileItem[],
  scenes: readonly Scene[],
  occupiedSceneIds?: ReadonlySet<string>,
) {
  const available = scenes.filter(scene => !occupiedSceneIds?.has(scene.sceneId)).sort((a, b) => a.seq - b.seq);
  return files.map((file, index) => ({ file, scene: available[index] ?? null }));
}
