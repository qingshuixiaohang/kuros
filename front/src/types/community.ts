export type AvatarTone = "blue" | "lavender" | "dark" | "gold";

export interface Guide {
  id: string;
  /** 演示数据与后端种子数据的稳定关联，仅用于本地回退展示。 */
  apiId?: string;
  category: string;
  title: string;
  excerpt: string;
  content?: string;
  /** 后端详情接口返回的首图；未返回时回退到演示素材。 */
  coverImageUrl?: string | null;
  author: string;
  /** 后端作者 ID；演示数据可省略并按昵称映射。 */
  authorId?: string;
  avatarUrl?: string | null;
  authorMark: string;
  avatarTone: AvatarTone;
  publishedAt: string;
  views: string;
  replies: number;
  likes: string;
  /** 列表接口的原始点赞数。likes 是展示缩写（"8.6k"），互动状态需要精确值做 ±1 与阈值判断。 */
  likeCount?: number;
  /** 列表接口的原始收藏数。Feed 收藏交互需精确值做 ±1，与详情/个人中心保持一致。 */
  favoriteCount?: number;
  tags: string[];
  /** 首图列表由帖子正文、列表封面字段或演示内容数据提供。 */
  mediaUrls?: string[];
  /**
   * ES 全文检索命中高亮片段（切片 #14 se-06）：key=字段名(title/excerpt/content)，
   * value=后端用 <mark> 包裹的命中片段列表。仅走 /api/v1/search 的搜索结果会填充，
   * 普通浏览（/api/v1/posts、mock demo）保持 undefined，渲染层据此回退到纯 title/excerpt。
   */
  highlight?: Record<string, string[]>;
}

export interface ToolItem {
  slug: "calculator" | "echo" | "team-builder";
  title: string;
  description: string;
  icon: "calculator" | "echo" | "team";
  iconSrc: string;
}

export type CharacterElement = "湮灭" | "导电" | "热熔" | "冷凝" | "气动" | "衍射";
export type CharacterWeapon = "迅刀" | "长刃" | "佩枪" | "臂铠" | "音感仪";

export interface CharacterSkill {
  name: string;
  type: "普通攻击" | "共鸣技能" | "共鸣解放" | "变奏技能" | "延奏技能" | "共鸣回路";
  description: string;
}

export interface CharacterAttributes {
  hp: number;
  atk: number;
  def: number;
  critRate: string;
  critDmg: string;
}

export interface Character {
  id: string;
  name: string;
  role: "输出" | "协同" | "辅助";
  title: string;
  image: string;
  description: string;
  guideId: string;
  element: CharacterElement;
  weapon: CharacterWeapon;
  rarity: 4 | 5;
  version: string;
  attributes: CharacterAttributes;
  skills: CharacterSkill[];
}
