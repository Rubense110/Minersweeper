from flask import Blueprint, current_app, jsonify, request
from declarative_selection import DeclarativeSelector, DeclarativeUnavailable
from .dependencies import get_manager
import threading

bp = Blueprint('declarative_selection', __name__)
_lock = threading.Lock()


@bp.post('/experiments/<experiment_id>/declarative-selection')
def select_declaratively(experiment_id):
    payload = request.get_json(silent=True)
    if payload is None: payload = {}
    if not isinstance(payload,dict):
        return jsonify(error='invalid_request',message='El cuerpo debe ser un objeto JSON.'),400
    store = get_manager().job_store
    with _lock:
        selector = current_app.config.get('declarative_selector')
        if selector is None or selector.store is not store:
            selector = DeclarativeSelector(store)
            current_app.config['declarative_selector'] = selector
    try:
        return jsonify(selector.evaluate(experiment_id,payload))
    except KeyError:
        return jsonify(error='not_found',message='No se encuentra el experimento o sus originales.'),404
    except DeclarativeUnavailable as exc:
        return jsonify(error='unavailable',message=str(exc)),409
    except (ValueError,TypeError) as exc:
        return jsonify(error='invalid_request',message=str(exc)),400
