import { api, confirmDialog, h, startPage, toast } from './console.js';

const form = document.getElementById('candidate-form');
const tenant = document.getElementById('candidate-tenant');
const file = document.getElementById('candidate-file');

async function manage(model) {
    const title = model.active ? '回滚模型' : '发布候选';
    const scope = {
        tenant_id: model.tenant_id,
        feature_version: model.feature_version,
    };
    if (!(await confirmDialog(title, `${model.tenant_id} / V${model.feature_version} / ${model.model_id}`, title))) return;
    try {
        if (model.active) {
            const result = await api.rollback({ ...scope, expected_generation: model.generation });
            toast(`已回滚到 ${result.restored}`);
        } else {
            await api.promoteModel({ ...scope, model_id: model.model_id });
            toast(`已发布 ${model.model_id}`);
        }
        await load();
    } catch (error) {
        toast(error.detail || error.message, 'error');
    }
}

function modelState(model, scoped, current) {
    if (scoped ? model.active : model.model_id === current) return '当前';
    if (model.rolled_back) return '已回滚';
    return scoped && !model.generation ? '候选' : '历史';
}

async function load() {
    const data = await api.models();
    const container = document.getElementById('model-table');
    const rollback = document.getElementById('rollback-button');
    rollback.hidden = Boolean(data.scoped);
    rollback.disabled = data.models.length < 2;
    if (data.scoped) {
        const previous = tenant.value;
        const tenants = await api.tenants();
        const available = tenants.filter((record) => !record.revoked);
        tenant.replaceChildren(...available.map((record) =>
            h('option', { value: record.tenant_id, text: record.tenant_id }),
        ));
        if (available.some((record) => record.tenant_id === previous)) tenant.value = previous;
        form.hidden = available.length === 0;
    }

    if (data.models.length === 0) {
        container.replaceChildren(h('p', { class: 'empty', text: '暂无候选或已发布模型。' }));
        return;
    }

    const rows = data.models.map((model) => {
        const state = modelState(model, data.scoped, data.current);
        const canRollback = model.active && data.models.some((other) =>
            other.tenant_id === model.tenant_id && other.feature_version === model.feature_version
            && other.model_id !== model.model_id && other.generation && !other.rolled_back,
        );
        const action = data.scoped && (canRollback || !model.active && !model.rolled_back)
            ? h('button', { type: 'button', class: 'btn btn--outlined', text: model.active ? '回滚' : '发布' })
            : null;
        action?.addEventListener('click', () => manage(model));
        return h('tr', {},
            h('td', { text: data.scoped ? `${model.tenant_id} / V${model.feature_version}` : 'V1' }),
            h('td', {}, h('span', { class: 'mono', text: model.model_id })),
            h('td', {}, h('span', { class: 'mono', text: model.dataset_id })),
            h('td', { text: model.trainer }),
            h('td', { text: `${model.cheat_like} / ${model.legit_like}` }),
            h('td', {}, h('span', { class: model.active ? 'chip chip--ok' : 'chip', text: state })),
            h('td', {}, action),
        );
    });

    const headings = ['租户 / 协议', 'model_id', 'dataset_id', '后端', '阈值 cheat/legit', '状态', '操作'];
    container.replaceChildren(h('table', {},
        h('thead', {}, h('tr', {}, headings.map((label) => h('th', { text: label })))),
        h('tbody', {}, rows),
    ));
}

form.addEventListener('submit', async (event) => {
    event.preventDefault();
    const button = form.querySelector('button');
    button.disabled = true;
    try {
        const artifact = JSON.parse(await file.files[0].text());
        const featureVersion = { 22: 1, 34: 2 }[artifact.feature_dimensions];
        if (!featureVersion) throw new Error('模型特征维度必须为 22 或 34');
        await api.importCandidate({ tenant_id: tenant.value, feature_version: featureVersion, artifact });
        form.reset();
        toast('已导入旁路候选');
        await load();
    } catch (error) {
        toast(error.detail || error.message, 'error');
    } finally {
        button.disabled = false;
    }
});

document.getElementById('rollback-button').addEventListener('click', async () => {
    if (!(await confirmDialog('回滚模型', '切回上一个已发布版本？', '回滚'))) return;
    try {
        const result = await api.rollback();
        toast(`已回滚到 ${result.restored}`);
        await load();
    } catch (error) {
        toast(error.detail || '回滚失败', 'error');
    }
});

startPage(load);
