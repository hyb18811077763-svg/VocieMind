const keys=['categoryId','brandId','productId','sku','channelId','startDate','endDate','days','problem'];
export function parseContext(query={}){const r={};for(const k of keys){const v=query[k];if(v!==undefined&&v!==null&&v!==''){if(['categoryId','brandId','productId','channelId','days'].includes(k)){if(Number.isFinite(Number(v)))r[k]=Number(v);}else r[k]=String(v);}}return r;}
export function analysisLocation(row,filters={}){const q=parseContext(filters);if(row){q.sku=row.sku;q.problem=row.problem;delete q.productId;}else delete q.problem;return{path:'/analysis',query:q};}
